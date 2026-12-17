package com.yangtze.bankwarning.ai.tool;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.security.SkillPathGuard;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 报告章节级局部编辑工具（Pi {@code edit} 局部编辑原语 + 快照防毁损保护）。
 *
 * <p>解决传统 {@code <!--REPORT-->} 全文覆写模式的两个高风险隐患：
 * <ol>
 *   <li>修改长报告时不必将数万字原文反复全量塞进 Prompt 与输出，极大节省 Token；</li>
 *   <li>局部替换指定章节前自动在 {@code reports/.snapshots/} 落盘原版备份快照，
 *       彻底杜绝模型输出截断导致原评估报告整份被覆写损坏。</li>
 * </ol>
 */
public class ReportPatchTools {

    private static final Logger log = LoggerFactory.getLogger(ReportPatchTools.class);
    private static final Pattern HEADING_PATTERN = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*$");
    private static final DateTimeFormatter SNAP_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private final Path reportsDir;

    public ReportPatchTools(Path reportsDir) {
        this.reportsDir = reportsDir.toAbsolutePath().normalize();
    }

    @Tool(name = "read_report_outline",
            description = "读取指定评估报告的章节大纲（标题层级、行号范围与字数），用于在局部修订报告前快速定位目标章节，避免读取整篇超长全文。")
    public String readReportOutline(
            @ToolParam(name = "report_filename", description = "报告文件名（纯文件名，如 report_task-1_20261201.md）") String reportFilename,
            AiCaller caller) {
        AiCaller who = AiCaller.orAnonymous(caller);
        if (!who.isAuthenticated()) {
            return AiCaller.ANONYMOUS_MESSAGE;
        }
        Path file;
        try {
            file = resolveSafeReportFile(reportFilename);
        } catch (IllegalArgumentException e) {
            return "非法报告文件名：" + e.getMessage();
        }
        if (!Files.isRegularFile(file)) {
            return "报告文件不存在：" + reportFilename;
        }
        try {
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            List<SectionRange> sections = parseSections(lines);
            if (sections.isEmpty()) {
                return "报告 " + file.getFileName() + "（共 " + lines.size() + " 行）未检测到 Markdown 标题章节。";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("报告 ").append(file.getFileName())
                    .append(" 章节大纲（共 ").append(lines.size()).append(" 行，").append(sections.size()).append(" 个章节）：\n");
            for (SectionRange sec : sections) {
                int bodyChars = 0;
                for (int i = sec.startLine; i <= sec.endLine; i++) {
                    bodyChars += lines.get(i).length();
                }
                sb.append(String.format("- %s %s（第 %d~%d 行，约 %d 字）\n",
                        "#".repeat(sec.level), sec.title, sec.startLine + 1, sec.endLine + 1, bodyChars));
            }
            return sb.toString();
        } catch (IOException e) {
            log.warn("[report-patch] 读取报告大纲失败: {}", file.getFileName(), e);
            return "读取报告失败：" + e.getMessage();
        }
    }

    @Tool(name = "patch_report_section",
            description = "对指定评估报告的某一个章节执行精确局部替换（保留其余所有章节原样不动），并在写入前自动备份原版快照。建议先调 read_report_outline 确认准确章节标题。")
    public String patchReportSection(
            @ToolParam(name = "report_filename", description = "报告文件名（纯文件名，如 report_task-1_20261201.md）") String reportFilename,
            @ToolParam(name = "section_heading", description = "要替换的目标章节标题文本（不含前缀 # 号，例如「建议措施」）") String sectionHeading,
            @ToolParam(name = "new_section_body", description = "该章节的新正文内容（不含章节标题行本身）") String newSectionBody,
            AiCaller caller) {
        AiCaller who = AiCaller.orAnonymous(caller);
        if (!who.isAuthenticated()) {
            return AiCaller.ANONYMOUS_MESSAGE;
        }
        if (sectionHeading == null || sectionHeading.isBlank()) {
            return "参数错误：section_heading 不能为空。";
        }
        if (newSectionBody == null) {
            return "参数错误：new_section_body 不能为 null。";
        }
        Path file;
        try {
            file = resolveSafeReportFile(reportFilename);
        } catch (IllegalArgumentException e) {
            return "非法报告文件名：" + e.getMessage();
        }
        if (!Files.isRegularFile(file)) {
            return "报告文件不存在：" + reportFilename;
        }
        try {
            String originalContent = Files.readString(file, StandardCharsets.UTF_8);
            List<String> lines = List.of(originalContent.split("\\R", -1));
            List<SectionRange> sections = parseSections(lines);
            String target = normalizeHeading(sectionHeading);
            SectionRange matched = null;
            for (SectionRange sec : sections) {
                if (normalizeHeading(sec.title).equals(target)) {
                    matched = sec;
                    break;
                }
            }
            if (matched == null) {
                String available = sections.stream().map(s -> s.title).reduce((a, b) -> a + " / " + b).orElse("无");
                return "未找到标题为「" + sectionHeading + "」的章节。可用章节：" + available;
            }

            // 写入前自动保存原版快照到 reports/.snapshots/
            Path snapshotDir = reportsDir.resolve(".snapshots").normalize();
            Files.createDirectories(snapshotDir);
            String snapName = file.getFileName() + "." + LocalDateTime.now().format(SNAP_FMT) + ".bak";
            Path snapPath = SkillPathGuard.safeResolve(snapshotDir, snapName);
            Files.writeString(snapPath, originalContent, StandardCharsets.UTF_8);

            // 仅替换该章节标题行之后的 body，保留标题行及文档其他全部章节
            List<String> rebuilt = new ArrayList<>();
            for (int i = 0; i <= matched.startLine; i++) {
                rebuilt.add(lines.get(i));
            }
            String trimmedBody = newSectionBody.strip();
            if (!trimmedBody.isEmpty()) {
                rebuilt.add("");
                rebuilt.addAll(List.of(trimmedBody.split("\\R", -1)));
                rebuilt.add("");
            }
            for (int i = matched.endLine + 1; i < lines.size(); i++) {
                rebuilt.add(lines.get(i));
            }
            String updatedContent = String.join("\n", rebuilt);
            Files.writeString(file, updatedContent, StandardCharsets.UTF_8);

            int oldBodyLines = Math.max(0, matched.endLine - matched.startLine);
            int newBodyLines = trimmedBody.isEmpty() ? 0 : trimmedBody.split("\\R", -1).length;
            log.info("[report-patch] patched {} section='{}' ({} -> {} lines), snapshot={}",
                    file.getFileName(), matched.title, oldBodyLines, newBodyLines, snapName);
            return String.format("章节「%s」已局部更新（正文 %d 行 → %d 行，其余章节保持不变）。已自动备份原版快照：%s",
                    matched.title, oldBodyLines, newBodyLines, snapName);
        } catch (IOException e) {
            log.error("[report-patch] 局部更新报告失败: {}", file.getFileName(), e);
            return "局部更新报告失败：" + e.getMessage();
        }
    }

    private Path resolveSafeReportFile(String reportFilename) {
        if (reportFilename == null || reportFilename.isBlank()) {
            throw new IllegalArgumentException("报告文件名不能为空");
        }
        String name = reportFilename.strip();
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || ".".equals(name) || "..".equals(name)) {
            throw new IllegalArgumentException("不允许包含路径分隔符或盘符: " + name);
        }
        return SkillPathGuard.safeResolve(reportsDir, name);
    }

    static List<SectionRange> parseSections(List<String> lines) {
        List<SectionRange> raw = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = HEADING_PATTERN.matcher(lines.get(i));
            if (m.matches()) {
                raw.add(new SectionRange(m.group(1).length(), m.group(2).strip(), i, lines.size() - 1));
            }
        }
        List<SectionRange> resolved = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            SectionRange cur = raw.get(i);
            int end = lines.size() - 1;
            for (int j = i + 1; j < raw.size(); j++) {
                if (raw.get(j).level <= cur.level) {
                    end = raw.get(j).startLine - 1;
                    break;
                }
            }
            resolved.add(new SectionRange(cur.level, cur.title, cur.startLine, Math.max(cur.startLine, end)));
        }
        return resolved;
    }

    private static String normalizeHeading(String heading) {
        return heading.strip().replaceFirst("^#+\\s*", "").strip();
    }

    record SectionRange(int level, String title, int startLine, int endLine) {}
}
