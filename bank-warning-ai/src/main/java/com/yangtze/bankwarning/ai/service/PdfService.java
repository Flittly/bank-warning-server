package com.yangtze.bankwarning.ai.service;

import com.yangtze.bankwarning.ai.security.PythonImportScanner;
import com.yangtze.bankwarning.ai.security.SkillSandboxExecutor;
import com.yangtze.bankwarning.ai.security.SkillMetadata;
import com.yangtze.bankwarning.ai.security.SkillOutputValidator;
import com.yangtze.bankwarning.ai.security.SkillPathGuard;
import com.yangtze.bankwarning.ai.security.SkillSecuritySettings;
import com.yangtze.bankwarning.ai.security.SkillSecuritySettingsProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class PdfService {

    private static final Logger log = LoggerFactory.getLogger(PdfService.class);

    /** 允许处理的输入文件后缀（小写比较） */
    private static final Set<String> ALLOWED_SUFFIXES = Set.of(".pdf", ".docx");

    @Value("${app.ai.skill.cache-dir:${user.dir}/.skills-cache}")
    private String cacheDir;

    @Value("${app.ai.pdf.fallback-scripts-dir:${user.dir}/src/main/resources/skills/pdf/scripts}")
    private String fallbackScriptsDir;

    /**
     * 允许读取的根目录，逗号分隔；留空时使用默认集合（项目工作目录 + 系统临时目录）。
     * 用于把 filePath 约束在可控范围内，避免 process_pdf 变成"读任意文件"的原语。
     */
    @Value("${app.ai.pdf.allowed-read-roots:}")
    private String allowedReadRootsRaw;

    /**
     * Docling 模型权重目录；空 = 用 docling 自己的默认缓存目录。
     *
     * <p>它是<b>跨进程配置</b>：Spring 只把它读进 Java 进程，Python 子进程看不到任何继承环境，
     * 必须由本类翻译成 {@code DOCLING_ARTIFACTS_PATH} 显式投喂（见 {@link #doclingEnv}）。
     */
    @Value("${app.ai.pdf.docling-artifacts-path:}")
    private String doclingArtifactsPath;

    /**
     * 单次 PDF 提取的超时下限（秒）；{@code <=0} 表示不单独抬升、以安全档位为准。
     *
     * <p>docling 冷启动要加载版面与表格模型，首次转换远超 pypdf 的毫秒级；
     * 档位超时（120s）对它不够，因此给 PDF 这一路单独留了覆盖值，不影响 word 等其它 skill。
     * 实际超时还会按页数上浮，见 {@link PdfPageEstimator}。
     */
    @Value("${app.ai.pdf.timeout-seconds:0}")
    private int pdfTimeoutSeconds;

    private final PythonImportScanner importScanner;
    private final SkillSandboxExecutor sandboxExecutor;
    private final SkillGovernanceService governance;
    private final SkillOutputValidator outputValidator;
    private final SkillVersionService versionService;
    private final SkillSecuritySettingsProvider settingsProvider;

    public PdfService(PythonImportScanner importScanner,
                      SkillSandboxExecutor sandboxExecutor,
                      SkillGovernanceService governance,
                      SkillOutputValidator outputValidator,
                      SkillVersionService versionService,
                      SkillSecuritySettingsProvider settingsProvider) {
        this.importScanner = importScanner;
        this.sandboxExecutor = sandboxExecutor;
        this.governance = governance;
        this.outputValidator = outputValidator;
        this.versionService = versionService;
        this.settingsProvider = settingsProvider;
    }

    public Map<String, Object> processPdf(String skillName, String scriptName, String filePath){
        log.info("[pdf] processPdf, skill={}, script={}, file={}", skillName, scriptName, filePath);
        String skill = skillName == null || skillName.isBlank() ? "pdf" : skillName.strip();
        // 一次执行取一份档位快照，保证同一次请求里各道闸门看到的是同一套参数
        SkillSecuritySettings settings = settingsProvider.settings();

        // 输入文件围栏：后缀白名单 + 读取根目录白名单（此前只检查"存在"，Agent 可借此读任意文件）
        Path pdfFile;
        try {
            pdfFile = resolveInputFile(filePath);
        } catch (IllegalArgumentException e) {
            log.warn("[pdf] 拒绝非法输入文件: {} ({})", filePath, e.getMessage());
            return Map.of("success", false, "error", "输入文件不被允许: " + e.getMessage());
        }
        if(!Files.isRegularFile(pdfFile)){
            return Map.of("success", false, "error", "PDF 文件不存在: " + filePath);
        }

        //解析脚本路径
        File scriptFile = resolveScript(skill, scriptName);
        if(scriptFile == null || !scriptFile.exists()){
            return Map.of("success", false,
                "error", "脚本不存在: skill=" + skillName + ", script=" + scriptName
                    + "（查找目录：" + cacheDir + "/" + skill + "/scripts, "
                    + fallbackScriptsDir + "）");
        }

        // 阶段三：读取 skill 元数据（版本 / 权限 / 输出契约），执行前做治理裁决
        Path skillDir = resolveActiveSkillDir(skill);
        SkillMetadata metadata = SkillMetadata.parse(skillDir);
        SkillGovernanceService.GovernanceDecision decision =
                governance.evaluate(skill, metadata.getVersion(), metadata.getPermissions());
        if (!decision.isAllowed()) {
            String detail = String.join("; ", decision.reasons());
            governance.recordAudit(skill, metadata.getVersion(), "EXECUTE_BLOCKED", detail, true);
            log.warn("[pdf] skill 被治理策略拒绝: skill={} version={} reasons={}", skill, metadata.getVersion(), detail);
            return Map.of("success", false, "error", "Skill 执行被治理策略拒绝: " + detail);
        }
        for (String warning : decision.warnings()) {
            log.warn("[pdf] skill 治理警告: skill={} version={} {}", skill, metadata.getVersion(), warning);
        }

        //执行前静态扫描脚本（是否参与由档位的静态扫描总开关决定）
        if (!settings.verifyEnabled()) {
            log.warn("[pdf] 静态扫描总开关已关闭（当前档位 {}），跳过危险 import 扫描: {}",
                    settings.profile(), scriptFile);
        } else {
            try {
                List<String> violations = importScanner.scanFile(scriptFile.toPath(),
                        PythonImportScanner.parsePermissions(scriptFile.toPath().getParent().getParent()));
                if (!violations.isEmpty() && settings.failOnViolation()) {
                    log.warn("[pdf] 脚本被静态扫描拦截: {} violations={}", scriptFile, String.join(", ", violations));
                    governance.recordAudit(skill, metadata.getVersion(), "EXECUTE_BLOCKED",
                            "静态扫描命中危险 import: " + String.join(", ", violations), true);
                    return Map.of("success", false, "error", "脚本未通过安全扫描: " + String.join(", ", violations));
                }
                if (!violations.isEmpty()) {
                    log.warn("[pdf] 脚本存在潜在危险 import（当前档位放行）: {} violations={}",
                            scriptFile, String.join(", ", violations));
                }
            } catch (Exception e) {
                log.warn("[pdf] 扫描脚本失败，拒绝执行: {} error={}", scriptFile, e.getMessage());
                return Map.of("success", false, "error", "脚本安全扫描失败: " + e.getMessage());
            }
        }

        try {
            Path pdfAbs = pdfFile.toAbsolutePath();

            // 超时按页数算：固定值对「几页电子版」富余、对「几十页扫描件」必定不够，
            // 而超时的后果是回落 pypdf（表格拍平、层级全丢）——所以宁可多等，
            // 也不要让一份 30 页的扫描件在 300 秒时被强杀。
            // 只有 .pdf 才估页：docx 这条路几毫秒就结束，按页算没有意义。
            // 档位值参与取大：配置留空时不能让按页算出的预算反而低于档位。
            boolean isPdf = pdfAbs.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".pdf");
            int pages = isPdf ? PdfPageEstimator.estimate(pdfAbs) : -1;
            int timeoutSeconds = PdfPageEstimator.budgetSeconds(
                    Math.max(pdfTimeoutSeconds, settings.sandboxTimeoutSeconds()), pages);
            if (isPdf) {
                log.info("[pdf] 页数估算 pages={} 超时预算={}s（配置 {}s / 档位 {}s），file={}",
                        pages > 0 ? pages : "未知", timeoutSeconds,
                        pdfTimeoutSeconds, settings.sandboxTimeoutSeconds(), pdfAbs.getFileName());
                if (PdfPageEstimator.exceedsLimit(pages)) {
                    // 提前说清楚：否则只能等满上限、看到一行 success=false 才反应过来
                    log.warn("[pdf] 该文件估 {} 页，按扫描件速率约需 {}s，已超过单次上限 {}s，"
                                    + "很可能超时后回落 pypdf；建议拆分上传: {}",
                            pages, PdfPageEstimator.expectedSeconds(pages),
                            SkillSandboxExecutor.MAX_TIMEOUT_OVERRIDE_SECONDS, pdfAbs.getFileName());
                }
            }

            // Docling 要读的东西必须同时满足两件事，少一件都等于没配：
            //   1) 以环境变量进子进程 —— 沙箱清空了继承环境、只回填 env-allowlist，
            //      白名单里既没有 DOCLING_ARTIFACTS_PATH 也没有 HF_HOME，Spring 侧配了也传不进去；
            //   2) 进只读根 —— bootstrap 的审计钩子会拦掉根外的一切 open，
            //      权重在读根外时 docling 会以 PermissionError 失败。
            Path artifacts = doclingArtifactsPathNormalized();
            Path hfCache = hfCacheDir();
            Map<String, String> extraEnv = new HashMap<>();
            extraEnv.put("PYTHONIOENCODING", "utf-8");
            List<Path> readRoots = new ArrayList<>();
            // 只挂"这一个输入文件"本身，而不是它所在的整个目录：
            // 避免脚本顺带拿到同目录下其它文件的读取权
            readRoots.add(pdfAbs);
            if (artifacts != null) {
                extraEnv.put("DOCLING_ARTIFACTS_PATH", artifacts.toString());
                readRoots.add(artifacts);
            }
            if (hfCache != null) {
                // 子进程没有 HOME/USERPROFILE（环境被清空），huggingface_hub 找不到默认缓存目录，
                // 必须显式告诉它权重在哪，否则会当成"没下过"去联网——而沙箱拒绝一切 socket。
                extraEnv.put("HF_HOME", hfCache.toString());
                readRoots.add(hfCache);
            }
            if (artifacts != null || hfCache != null) {
                // 离线模式让"模型没预置"立刻失败并给出明确原因，好过被 socket 拦截后
                // 报成一句看不出因果的 ProxyError / ConnectionError。
                extraEnv.put("HF_HUB_OFFLINE", "1");
            } else {
                log.warn("[pdf] 未找到 docling 模型目录（配置为空且 HuggingFace 缓存不存在），"
                        + "PDF 将回落 pypdf，表格与层级会丢失");
            }

            // 统一走阶段二沙箱执行器：环境白名单 + 强超时 + 输出上限 + audit hook/rlimit
            SkillSandboxExecutor.SandboxRequest sandboxReq = SkillSandboxExecutor.SandboxRequest.builder()
                    .script(scriptFile.toPath().toAbsolutePath())
                    .skillDir(skillDir.toAbsolutePath())
                    .args(List.of(pdfAbs.toString()))
                    .readRoots(readRoots)
                    .extraEnv(extraEnv)
                    .timeoutSeconds(timeoutSeconds)
                    .useUvProject(true)
                    .build();
            SkillSandboxExecutor.SandboxResult result = sandboxExecutor.execute(sandboxReq);

            if (result.isTimedOut()) {
                // 把「估几页、给多久」写进错误里：否则调用方只看到"超时"，
                // 没法判断是文件太大、还是模型没加载起来卡住了。
                String hint = pages > 0
                        ? "（该文件估 " + pages + " 页，按扫描件速率约需 "
                            + PdfPageEstimator.expectedSeconds(pages) + "s，本次上限 " + timeoutSeconds + "s）"
                        : "";
                return Map.of("success", false, "error",
                        "脚本执行超时（沙箱 " + result.getMode() + "，" + result.getDurationMs() + "ms 后强杀）" + hint);
            }
            if (result.isOutputTruncated()) {
                log.warn("[pdf] 脚本输出超过沙箱上限，已截断");
            }
            if (result.getExitCode() != 0) {
                governance.recordAudit(skill, metadata.getVersion(), "EXECUTE_FAILED",
                        "exit=" + result.getExitCode() + " stderr=" + trimTo(result.getStderr(), 500), true);
                return Map.of("success", false, "error",
                        "脚本执行失败: " + trimTo(result.getStderr(), 2000));
            }

            // 阶段三：输出契约校验。是否强制由档位决定：
            //   标准/严格档 —— 失败即拒绝，绝不透传不可信输出；
            //   宽松档     —— 仅告警 + 审计，仍透传（本地开发时便于看到原始输出）
            SkillOutputValidator.ValidationResult outputCheck = outputValidator.validate(metadata, result);
            if (!outputCheck.isValid()) {
                if (settings.enforceOutputContract()) {
                    governance.recordAudit(skill, metadata.getVersion(), "OUTPUT_INVALID",
                            outputCheck.getReason(), true);
                    log.warn("[pdf] 脚本输出未通过校验: skill={} version={} reason={}",
                            skill, metadata.getVersion(), outputCheck.getReason());
                    return Map.of("success", false, "error", "脚本输出未通过校验: " + outputCheck.getReason());
                }
                governance.recordAudit(skill, metadata.getVersion(), "OUTPUT_INVALID",
                        outputCheck.getReason() + "（当前档位 " + settings.profile() + " 不强制，已透传）", false);
                log.warn("[pdf] 脚本输出未通过校验但当前档位不强制，已透传: skill={} reason={}",
                        skill, outputCheck.getReason());
            }
            governance.recordAudit(skill, metadata.getVersion(), "EXECUTE_OK",
                    "exit=" + result.getExitCode() + " durationMs=" + result.getDurationMs()
                            + " profile=" + settings.profile(), false);
            return Map.of("success", true, "content", result.getStdout());
        } catch (Exception e) {
            log.error("[pdf] execute failed", e);
            return Map.of("success", false, "error", e.getMessage());
        }
    }

    /**
     * 解析要执行的脚本路径。
     *
     * 安全约束：脚本必须来自下方三个白名单目录之一，不接受调用方传入的任意路径
     * （杜绝"绝对路径直执行"），且每个目录内都经 SkillPathGuard 防 ../ 逃逸。
     */
    private File resolveScript(String skillName, String scriptName){
        if (scriptName == null || scriptName.isBlank()) return null;

        String skill = skillName == null || skillName.isBlank() ? "pdf" : skillName.strip();

        // 1. 优先当前生效版本的 .skills-cache/<skill>/<version>/scripts/
        File fromCache = resolveWithinCache(skill, scriptName);
        if(fromCache != null && fromCache.exists()) return fromCache;

        // 2 & 3. 历史 pdf 目录回退仅限 skill == "pdf"：
        // 严禁非 pdf skill（如 word）跨 skill 回退到 pdf/scripts，防止「按 A 的权限裁决、跑 B 的代码」。
        if ("pdf".equalsIgnoreCase(skill)) {
            File fromFallback = resolveWithin(fallbackScriptsDir, scriptName);
            if(fromFallback != null && fromFallback.exists()) return fromFallback;

            File fromUserDir = resolveWithin(
                    new File(System.getProperty("user.dir"), "src/main/resources/skills/pdf/scripts").getAbsolutePath(),
                    scriptName);
            if(fromUserDir != null && fromUserDir.exists()) return fromUserDir;
        }

        return null;
    }

    /** 在 cache 目录内安全解析脚本路径，防 ../ 逃逸 */
    private File resolveWithinCache(String skill, String scriptName){
        try {
            Path base = resolveActiveSkillDir(skill).resolve("scripts").toAbsolutePath().normalize();
            return SkillPathGuard.safeResolve(base, scriptName).toFile();
        } catch (IllegalArgumentException e) {
            log.warn("[pdf] 非法脚本路径: skill={} script={} reason={}", skill, scriptName, e.getMessage());
            return null;
        }
    }

    /** 解析当前生效版本的 skill 目录：ACTIVE 版本目录 → 版本目录兜底 → 旧布局 .skills-cache/<skill> */
    private Path resolveActiveSkillDir(String skill) {
        return versionService.resolveActiveDir(skill)
                .orElseGet(() -> Paths.get(cacheDir, skill).toAbsolutePath().normalize());
    }

    /** 在任意基础目录内安全解析，防 ../ 逃逸 */
    private File resolveWithin(String baseDir, String scriptName){
        try {
            Path base = Paths.get(baseDir).toAbsolutePath().normalize();
            return SkillPathGuard.safeResolve(base, scriptName).toFile();
        } catch (IllegalArgumentException e) {
            log.warn("[pdf] 非法脚本路径: base={} script={} reason={}", baseDir, scriptName, e.getMessage());
            return null;
        }
    }

    /**
     * 校验并解析待处理的输入文件路径。
     *
     * 安全约束（此前完全缺失，只检查了"文件存在"）：
     *   1. 后缀必须在白名单内（.pdf / .docx），杜绝把它当"读任意文件"的原语；
     *   2. 路径必须落在允许的读取根目录之内，越界一律拒绝。
     *
     * 允许根默认取"项目工作目录 + 系统临时目录"（后者是 /knowledge/upload 落临时文件的位置），
     * 可用 app.ai.pdf.allowed-read-roots 显式覆盖（逗号分隔）。
     *
     * @throws IllegalArgumentException 路径为空、后缀不允许、或落在允许根之外
     */
    private Path resolveInputFile(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("文件路径不能为空");
        }
        Path candidate = Paths.get(filePath).toAbsolutePath().normalize();

        String name = candidate.getFileName() == null
                ? "" : candidate.getFileName().toString().toLowerCase(Locale.ROOT);
        if (ALLOWED_SUFFIXES.stream().noneMatch(name::endsWith)) {
            throw new IllegalArgumentException("仅支持 PDF / DOCX 文件: " + name);
        }

        List<Path> roots = allowedReadRoots();
        for (Path root : roots) {
            if (candidate.startsWith(root)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("文件不在允许读取的目录内: " + candidate + "（允许根：" + roots + "）");
    }

    /**
     * 显式配置的 docling artifacts 目录；未配置返回 {@code null}。
     *
     * <p>配错（目录不存在）也原样返回：让 docling 带着真实路径去失败，
     * 比默默换成默认目录更容易定位。
     */
    Path doclingArtifactsPathNormalized() {
        if (doclingArtifactsPath == null || doclingArtifactsPath.isBlank()) {
            return null;
        }
        return Paths.get(doclingArtifactsPath.strip()).toAbsolutePath().normalize();
    }

    /**
     * HuggingFace 缓存根：docling 的模型权重实际落在这里（不是 {@code ~/.cache/docling}，
     * 那个目录只放运行期工作文件）。目录不存在返回 {@code null}。
     */
    Path hfCacheDir() {
        String hfHome = System.getenv("HF_HOME");
        Path base = hfHome != null && !hfHome.isBlank()
                ? Paths.get(hfHome.strip())
                : Paths.get(System.getProperty("user.home", "."), ".cache", "huggingface");
        return Files.isDirectory(base) ? base.toAbsolutePath().normalize() : null;
    }

    /** 解析允许读取的根目录列表；配置为空时回退到默认集合 */
    private List<Path> allowedReadRoots() {
        List<Path> roots = new ArrayList<>();
        if (allowedReadRootsRaw != null && !allowedReadRootsRaw.isBlank()) {
            for (String part : allowedReadRootsRaw.split(",")) {
                if (!part.isBlank()) {
                    roots.add(Paths.get(part.strip()).toAbsolutePath().normalize());
                }
            }
        }
        if (roots.isEmpty()) {
            roots.add(Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize());
            String tmp = System.getProperty("java.io.tmpdir");
            if (tmp != null && !tmp.isBlank()) {
                roots.add(Paths.get(tmp).toAbsolutePath().normalize());
            }
        }
        return roots;
    }

    private static String trimTo(String text, int max) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max) + "...(truncated)";
    }
}
