package com.yangtze.bankwarning.ai.tool;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.service.ChatEvidence;
import com.yangtze.bankwarning.ai.service.ToolResultSpillStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

public class RiskDataTools {

    private static final Logger log = LoggerFactory.getLogger(RiskDataTools.class);
    private final JdbcTemplate jdbcTemplate;
    private final ToolResultSpillStore spillStore;

    public RiskDataTools(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, null);
    }

    public RiskDataTools(JdbcTemplate jdbcTemplate, ToolResultSpillStore spillStore) {
        this.jdbcTemplate = jdbcTemplate;
        this.spillStore = spillStore;
    }

    /**
     * 查询一个任务的全部断面风险结果。
     *
     * <p><b>归属校验在 SQL 里做（{@code EXISTS} 子查询），不额外查一次库</b>：
     * 早先这条 SQL 只有 {@code WHERE r.task_id = ?}，只要知道 task_id 就能读别人的数据
     * （{@code search_tasks} 又会把 id 泄露出去），构成完整的越权链。
     *
     * <p>为什么用 {@code EXISTS} 而不是 {@code JOIN tasks}：{@code tasks.task_id} 没有唯一约束
     * （主键是自增 id），JOIN 在存在重复 task_id 时会把结果行数放大，报告里的断面数就虚高了。
     *
     * <p>无权与不存在**返回同一句话术**，否则普通用户可以靠回显差异枚举出别人的 task_id。
     *
     * @param caller 由 {@code RuntimeContext} 注入的身份（无 {@code @ToolParam} ⇒ 不进 Schema）
     */
    @Tool(name = "query_risk_data", description = "查询任务的所有断面风险评估数据，包括断面信息、风险等级、指标数据和所属银行")
    public String queryRiskData(@ToolParam(name = "task_id", description = "任务ID") String taskId,
                                AiCaller caller, ChatEvidence evidence) {
        AiCaller who = AiCaller.orAnonymous(caller);
        log.info("[tool] querying risk data, taskId={}, caller={}", taskId, who);
        if (!who.isAuthenticated()) {
            return AiCaller.ANONYMOUS_MESSAGE;
        }

        Supplier<String> query = () -> renderTask(taskId, null, who, evidence);
        String rendered = evidence == null ? query.get() : evidence.lookup(ChatEvidence.Kind.R, "task:" + taskId, query);
        return spillStore == null
                ? rendered
                : spillStore.spillIfNeeded("query_risk_data:" + taskId, rendered, who);
    }

    @Tool(name = "query_bank_evidence", description = "按已确认的任务 ID 和岸段 ID 查询该岸段内断面的存储风险结果及等级统计。")
    public String queryBankEvidence(@ToolParam(name = "task_id", description = "任务ID") String taskId,
                                    @ToolParam(name = "bank_id", description = "岸段ID") String bankId,
                                    AiCaller caller, ChatEvidence evidence) {
        AiCaller who = AiCaller.orAnonymous(caller);
        if (!who.isAuthenticated()) {
            return AiCaller.ANONYMOUS_MESSAGE;
        }
        if (taskId == null || taskId.isBlank() || bankId == null || bankId.isBlank()) {
            return "请提供准确的任务 ID 和岸段 ID。";
        }
        String task = taskId.strip();
        String bank = bankId.strip();
        Supplier<String> query = () -> renderTask(task, bank, who, evidence);
        String rendered = evidence == null ? query.get()
                : evidence.lookup(ChatEvidence.Kind.R, "bank:" + task + "\u0000" + bank, query);
        return spillStore == null
                ? rendered
                : spillStore.spillIfNeeded("query_bank_evidence:" + task + "/" + bank, rendered, who);
    }

    @Tool(name = "query_section_evidence", description = "按真实任务 ID 和断面 ID 查一个断面的存储风险等级、原始指标字段和结果沿用或人工编辑状态。")
    public String querySectionEvidence(@ToolParam(name = "task_id", description = "任务ID") String taskId,
                                       @ToolParam(name = "section_id", description = "准确的断面ID") String sectionId,
                                       AiCaller caller, ChatEvidence evidence) {
        AiCaller who = AiCaller.orAnonymous(caller);
        if (!who.isAuthenticated()) {
            return AiCaller.ANONYMOUS_MESSAGE;
        }
        if (taskId == null || taskId.isBlank() || sectionId == null || sectionId.isBlank()) {
            return "请提供准确的任务 ID 和断面 ID。";
        }
        String task = taskId.strip();
        String section = sectionId.strip();
        SectionKey key = new SectionKey(task, section);
        Supplier<String> query = () -> renderSection(key, loadRows(null, null, List.of(key), who), evidence);
        return evidence == null ? query.get()
                : evidence.lookup(ChatEvidence.Kind.R, "section:" + task + "\u0000" + section, query);
    }

    @Tool(name = "query_attached_section_evidence",
            description = "批量读取本轮从地图引用的所有已核实断面风险结果。适合比较多个断面的等级与指标，按任务和断面分别返回证据。")
    public String queryAttachedSectionEvidence(AiCaller caller, ChatEvidence evidence) {
        AiCaller who = AiCaller.orAnonymous(caller);
        if (!who.isAuthenticated()) {
            return AiCaller.ANONYMOUS_MESSAGE;
        }
        if (evidence == null || evidence.attachedSections().isEmpty()) {
            return "本轮没有已核实的附加断面，请用户从结果地图加入断面。";
        }
        List<SectionKey> selected = evidence.attachedSections().stream()
                .map(object -> new SectionKey(object.taskId(), object.objectId())).toList();
        return evidence.lookup(ChatEvidence.Kind.R, "attached-sections", () -> {
            Map<SectionKey, List<Map<String, Object>>> bySection = loadRows(null, null, selected, who)
                    .stream().collect(Collectors.groupingBy(row -> new SectionKey(
                            String.valueOf(row.get("task_id")), String.valueOf(row.get("section_id")))));
            return selected.stream().map(key -> renderSection(key, bySection.getOrDefault(key, List.of()), evidence))
                    .collect(Collectors.joining("\n\n"));
        });
    }

    /**
     * 强类型能力直调入口（Capability Seam）：供确定性工作流（如 {@code ReportWorkflowService} Step 1）直接消费，
     * 复用同一份 SQL 与 {@link AiCaller} 归属校验，避免经过 LLM 转述和文本正则解析，且不触发 Spill 截断。
     */
    public TaskSectionsSnapshot queryTaskSectionsDirect(String taskId, AiCaller caller) {
        AiCaller who = AiCaller.orAnonymous(caller);
        if (!who.isAuthenticated()) {
            return new TaskSectionsSnapshot(false, AiCaller.ANONYMOUS_MESSAGE, List.of());
        }
        List<Map<String, Object>> rows = loadRows(taskId, null, List.of(), who);
        if (rows.isEmpty()) {
            return new TaskSectionsSnapshot(false,
                    AiCaller.NOT_FOUND_MESSAGE + "（task_id: " + taskId + "）",
                    List.of());
        }
        int[] counts = new int[3];
        List<SectionRecord> records = new ArrayList<>(rows.size());
        StringBuilder details = new StringBuilder();
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            int level = riskLevel(row);
            if (level >= 4) counts[0]++;
            else if (level >= 2) counts[1]++;
            else counts[2]++;

            String name = String.valueOf(row.getOrDefault("section_name", "未知"));
            String rawId = sectionIdText(row);
            String sectionId = "未知".equals(rawId) ? null : rawId;
            String bankName = String.valueOf(row.getOrDefault("bank_name", ""));
            String riskValue = String.valueOf(row.getOrDefault("risk_value", "无"));
            Double lng = row.get("start_lng") instanceof Number n ? n.doubleValue() : null;
            Double lat = row.get("start_lat") instanceof Number n ? n.doubleValue() : null;
            records.add(new SectionRecord(name, sectionId, bankName, level, riskValue, lng, lat));

            if (i > 0) details.append('\n');
            details.append(sectionLine(row, level));
        }
        String formatted = String.format(
                "任务 %s 的风险评估结果（共 %d 个断面）：\n高风险：%d 个 | 中风险：%d 个 | 低风险：%d 个\n\n详细数据：\n%s",
                taskId, rows.size(), counts[0], counts[1], counts[2], details);
        return new TaskSectionsSnapshot(true, formatted, records);
    }

    /** 确定性直调返回的结构化断面行。 */
    public record SectionRecord(String name, String sectionId, String bankName,
                                int level, String riskValue, Double lng, Double lat) {}

    /** 确定性直调返回的完整快照（结构化列表 + 人类/LLM 可读摘要文本）。 */
    public record TaskSectionsSnapshot(boolean found, String formattedText, List<SectionRecord> sections) {}

    private record SectionKey(String taskId, String sectionId) {}

    private String renderTask(String taskId, String bankId, AiCaller who, ChatEvidence evidence) {
        List<Map<String, Object>> rows = loadRows(taskId, bankId, List.of(), who);
        String scope = bankId == null ? taskId : taskId + " · 岸段 " + bankId;
        if (rows.isEmpty()) {
            return AiCaller.NOT_FOUND_MESSAGE + "（task_id: " + taskId
                    + (bankId == null ? "" : "，bank_id: " + bankId) + "）";
        }

        int[] counts = new int[3]; // high, medium, low
        String details = rows.stream().map(row -> {
            int level = riskLevel(row);
            if (level >= 4) counts[0]++;
            else if (level >= 2) counts[1]++;
            else counts[2]++;
            return sectionLine(row, level);
        }).collect(Collectors.joining("\n"));

        String result = String.format(
                "任务 %s 的风险评估结果（共 %d 个断面）：\n高风险：%d 个 | 中风险：%d 个 | 低风险：%d 个\n\n详细数据：\n%s",
                scope, rows.size(), counts[0], counts[1], counts[2], details);
        return evidence == null ? result : evidence.risk(scope, "任务 " + scope + " · 存储风险结果汇总", result);
    }

    private String renderSection(SectionKey key, List<Map<String, Object>> rows, ChatEvidence evidence) {
        String taskId = key.taskId();
        String sectionId = key.sectionId();
        if (rows.isEmpty()) {
            return AiCaller.NOT_FOUND_MESSAGE + "（task_id: " + taskId + "，section_id: " + sectionId + "）";
        }
        if (rows.size() != 1) {
            return "同一断面存在多条结果，暂时无法确认应采用哪一条（task_id: "
                    + taskId + "，section_id: " + sectionId + "）。";
        }
        Map<String, Object> row = rows.getFirst();
        String label = "任务 " + taskId + " · 断面 " + sectionId + " · 存储风险结果";
        int level = riskLevel(row);
        String levelText = level >= 1 && level <= 4 ? Integer.toString(level) : "缺失或超出等级范围";
        String result = "断面名称：" + row.getOrDefault("section_name", "未知")
                + "\n岸段名称：" + row.getOrDefault("bank_name", "未知")
                + "\n存储风险等级：" + levelText
                + "\n起点坐标：" + coordText(row)
                + "\n指标存储值：" + row.get("stored_indicators")
                + "\n沿用其他任务结果：" + (Boolean.TRUE.equals(row.get("copied_result")) ? "有记录" : "无记录")
                + "\n人工编辑记录：" + (Boolean.TRUE.equals(row.get("manually_edited")) ? "有" : "无")
                + "\n本工具未核实断面生成批次或评分版本。";
        return evidence == null ? label + "\n" + result : evidence.risk(taskId + "\u0000" + sectionId, label, result);
    }

    private List<Map<String, Object>> loadRows(String taskId, String bankId, List<SectionKey> selected, AiCaller who) {
        // 坐标必须一并查回：报告要按经纬度分区汇总（与出图同一套分区），
        // 且 Step 4 的天气查询需要 (lng, lat)——此前不带坐标，天气只能拿到 null。
        // 口径与 VisualizationService.queryRiskData 完全一致：
        // 断面端点在 cross_sections.geom 上（banks.geom 不被写入，不要用它）。
        boolean detailed = !selected.isEmpty();
        StringBuilder sql = new StringBuilder("SELECT r.task_id, r.section_id, cs.section_name, r.risk_level, ")
                .append("r.indicators->>'result' as risk_value, b.bank_name, ")
                .append("ST_X(ST_StartPoint(cs.geom)) as start_lng, ")
                .append("ST_Y(ST_StartPoint(cs.geom)) as start_lat, ")
                .append("ST_X(ST_EndPoint(cs.geom)) as end_lng, ")
                .append("ST_Y(ST_EndPoint(cs.geom)) as end_lat ");
        if (detailed) {
            sql.append(", r.indicators::text AS stored_indicators, (r.source_task_id IS NOT NULL) AS copied_result, ")
                    .append("(r.edit_state IS NOT NULL) AS manually_edited ");
        }
        sql.append("FROM bank_risk_results r ")
                .append("LEFT JOIN cross_sections cs ON r.section_id = cs.section_id ");
        if (detailed) {
            sql.append("AND cs.task_id = r.task_id AND cs.deleted_at IS NULL ");
        }
        sql.append("LEFT JOIN banks b ON COALESCE(cs.bank_id, r.bank_id) = b.bank_id ")
                .append("WHERE r.deleted_at IS NULL ")
                // 人工标记无效的断面不进报告取数：与前端图面、风险段汇总同一口径，
                // 否则「我明明藏起来的断面」会重新出现在报告文字里。
                .append("AND COALESCE(cs.manual_invalid, false) = false ");
        List<Object> args = new ArrayList<>();
        if (detailed) {
            sql.append("AND (r.task_id, r.section_id) IN (")
                    .append(String.join(", ", Collections.nCopies(selected.size(), "(?, ?)"))).append(") ");
            for (SectionKey key : selected) {
                args.add(key.taskId());
                args.add(key.sectionId());
            }
        } else {
            sql.append("AND r.task_id = ? ");
            args.add(taskId);
        }
        if (bankId != null) {
            sql.append("AND COALESCE(cs.bank_id, r.bank_id) = ? ");
            args.add(bankId);
        }
        if (detailed || !who.seeAll()) {
            sql.append("AND EXISTS (SELECT 1 FROM tasks t WHERE t.task_id = r.task_id")
                    .append(" AND t.deleted_at IS NULL");
            if (!who.seeAll()) {
                sql.append(" AND t.user_id = ?");
                args.add(who.userId());
            }
            sql.append(") ");
        }
        sql.append("ORDER BY r.risk_level DESC");

        return jdbcTemplate.queryForList(sql.toString(), args.toArray());
    }

    private static int riskLevel(Map<String, Object> row) {
        Object value = row.get("risk_level");
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * 单条断面行的文本形式。
     *
     * <p>**这是订阅契约的生产端**：报告工作流 Step 1 让模型原样返回本输出，随后
     * {@code ReportWorkflowService.parseRiskRows} 按正则把 名称 / ID / 等级 / 坐标
     * 解析回来。段与段之间用 {@code |} 分隔，任何一段都不能含 {@code |} 或 {@code （}。
     *
     * <p>ID 段是 Step 5 取剖面的唯一依据（见 {@link #sectionIdText}），
     * 删掉它会让报告里的断面图整批消失，且**不报错**。
     */
    public static String sectionLine(Map<String, Object> row, int level) {
        String sectionName = String.valueOf(row.getOrDefault("section_name", "未知"));
        String riskValue = String.valueOf(row.getOrDefault("risk_value", "无"));
        String bankName = String.valueOf(row.getOrDefault("bank_name", ""));
        return String.format("  - 断面：%s（%s）| ID：%s | 风险等级：%d | 评估指标：%s | 坐标：%s",
                sectionName, bankName, sectionIdText(row), level, riskValue, coordText(row));
    }

    /**
     * 断面起点坐标的文本形式：{@code (经度, 纬度)}，6 位小数；缺失时返回「未知」。
     *
     * <p>这段格式是**订阅契约**：报告工作流按 `坐标：(lng, lat)` 正则解析回坐标，
     * 用于「按经纬度分区汇总」与 Step 4 的天气查询。改格式要同步
     * {@code ReportWorkflowService.COORD_PATTERN}。
     */
    static String coordText(Map<String, Object> row) {
        Object lng = row.get("start_lng");
        Object lat = row.get("start_lat");
        if (lng instanceof Number l && lat instanceof Number a) {
            return String.format("(%.6f, %.6f)", l.doubleValue(), a.doubleValue());
        }
        return "未知";
    }

    /**
     * 断面 ID 的文本形式；缺失时返回「未知」。
     *
     * <p>这段同样是**订阅契约**：报告工作流 Step 5 要拿它去查 {@code section_profiles}
     * 生成断面图（{@code queryProfiles} 按 {@code section_id} 过滤）。
     *
     * <p>以前这里刻意没输出 ID，Step 5 的提示词只好写「ID 暂用断面名」，
     * 而库里 {@code section_name} 与 {@code section_id} 是两套值
     * （如「断面6」vs {@code sec-task-1782124930426-5}，实测 867 行里零重合）
     * ⇒ 查不到剖面 ⇒ 报告里两张断面图永远缺图。改格式要同步
     * {@code ReportWorkflowService.SECTION_ID_PATTERN}。
     */
    static String sectionIdText(Map<String, Object> row) {
        Object sectionId = row.get("section_id");
        if (sectionId == null) {
            return "未知";
        }
        String text = String.valueOf(sectionId).trim();
        return text.isEmpty() ? "未知" : text;
    }
}
