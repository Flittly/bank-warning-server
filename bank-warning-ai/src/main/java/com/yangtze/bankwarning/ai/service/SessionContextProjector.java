package com.yangtze.bankwarning.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangtze.bankwarning.ai.store.ChatSessionNodeStore;
import com.yangtze.bankwarning.ai.store.ChatSessionNodeStore.NodeType;
import com.yangtze.bankwarning.ai.store.ChatSessionNodeStore.SessionNode;
import com.yangtze.bankwarning.ai.store.ChatSessionNodeStore.Visibility;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.UserMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 树状会话上下文投影与领域 Compaction 服务（Pi {@code convertToLlm} + DSH {@code SessionProjection}）。
 *
 * <p>核心职责：
 * <ol>
 *   <li><b>双层消息投影</b>：从 {@link ChatSessionNodeStore} 读取当前分支（含 Fork 祖先），
 *       自动跳过 {@link Visibility#QUARANTINED} 失败/驳回节点，剥离历史 {@code [R#]/[K#]} 编号防止冒充本轮有效证据；</li>
 *   <li><b>垂直领域结构化 Compaction</b>：当活跃上下文超过字符阈值时，将早期轮次压缩为结构化
 *       {@link NodeType#COMPACTION} 节点写入树中，固定保留 {@code locked_entities}（taskId / sectionId / 岸段）、
 *       {@code verified_facts}、{@code open_gaps} 与 {@code report_refs}；</li>
 *   <li><b>原子记录提交与隔离</b>：审稿通过才写入 {@code COMMITTED} 的 USER/ASSISTANT 节点；
 *       审稿驳回/超时/异常仅挂 {@code QUARANTINED} 的 ATTEMPT 节点，不摧毁前序已核实历史。</li>
 * </ol>
 */
@Service
public class SessionContextProjector {

    private static final Logger log = LoggerFactory.getLogger(SessionContextProjector.class);
    private static final Pattern HISTORICAL_CITATION = Pattern.compile("\\[([KR]\\d+)]");
    private static final Pattern ENTITY_ID_PATTERN = Pattern.compile("(?:task-[A-Za-z0-9_-]+|sec-[A-Za-z0-9_-]+|bank-[A-Za-z0-9_-]+)");
    private static final Pattern REPORT_FILE_PATTERN = Pattern.compile("report_[A-Za-z0-9_-]+\\.md");
    private static final String EVIDENCE_LIST_MARKER = "\n\n**证据来源**";

    private final ChatSessionNodeStore nodeStore;
    private final ObjectMapper objectMapper;
    private final int compactionTriggerChars;
    private final int retainRecentNodes;
    private final int maxProjectedChars;

    @Autowired
    public SessionContextProjector(
            ChatSessionNodeStore nodeStore,
            ObjectMapper objectMapper,
            @Value("${app.ai.session.compaction-trigger-chars:12000}") int compactionTriggerChars,
            @Value("${app.ai.session.retain-recent-nodes:6}") int retainRecentNodes,
            @Value("${app.ai.session.max-projected-chars:8000}") int maxProjectedChars) {
        this.nodeStore = nodeStore;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.compactionTriggerChars = Math.max(2000, compactionTriggerChars);
        this.retainRecentNodes = Math.max(2, retainRecentNodes);
        this.maxProjectedChars = Math.max(1500, maxProjectedChars);
    }

    /** 便于单测直构造。 */
    public static SessionContextProjector withThresholds(
            ChatSessionNodeStore store, int compactionTriggerChars, int retainRecentNodes, int maxProjectedChars) {
        return new SessionContextProjector(store, new ObjectMapper(),
                compactionTriggerChars, retainRecentNodes, maxProjectedChars);
    }

    /**
     * 投影当前会话分支为发给 LLM 的干净 {@link Msg} 列表（从最近一个 {@code COMPACTION} 节点起）。
     * 严格跳过 {@link Visibility#QUARANTINED} 节点，并对历史 {@code [R#]/[K#]} 编号做去伪装处理。
     */
    public List<Msg> projectForLlm(String sessionId, Long ownerUserId) {
        List<SessionNode> active = activeCommittedWindow(sessionId, ownerUserId);
        if (active.isEmpty()) {
            return List.of();
        }
        List<Msg> messages = new ArrayList<>(active.size());
        for (SessionNode node : active) {
            String text = sanitizeHistoricalText(node.llmText());
            if (text.isBlank()) {
                continue;
            }
            if (node.nodeType() == NodeType.USER || node.nodeType() == NodeType.COMPACTION) {
                messages.add(new UserMessage("user", text));
            } else if (node.nodeType() == NodeType.ASSISTANT) {
                messages.add(new AssistantMessage(text));
            }
        }
        return messages;
    }

    /**
     * 将干净分支历史投影为紧凑结构化文本块，用于无缝注入当前轮 Prompt（与 Fork 祖先及单轮隔离兼容）。
     */
    public String projectHistoryBlock(String sessionId, Long ownerUserId) {
        List<SessionNode> active = activeCommittedWindow(sessionId, ownerUserId);
        if (active.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("以下是本会话已核实的历史对话背景（含分支继承，仅供衔接上下文；历史结论与编号不可替代本轮取证）：\n");
        int used = sb.length();
        for (SessionNode node : active) {
            String text = sanitizeHistoricalText(node.llmText());
            if (text.isBlank()) {
                continue;
            }
            String prefix = switch (node.nodeType()) {
                case COMPACTION -> "[历史摘要] ";
                case USER -> "用户：";
                case ASSISTANT -> "助手：";
                case ATTEMPT -> "";
            };
            if (prefix.isEmpty()) {
                continue;
            }
            String clipped = text.length() > 1200 ? text.substring(0, 1200) + "…" : text;
            String line = prefix + clipped + "\n";
            if (used + line.length() > maxProjectedChars) {
                break;
            }
            sb.append(line);
            used += line.length();
        }
        return used > 80 ? sb.append('\n').toString() : "";
    }

    /**
     * 本轮审稿通过并发布后，原子追加 {@code USER -> ASSISTANT} 两个 {@code COMMITTED} 节点；
     * 若活跃窗口字符数达到阈值，自动在树中追加一个领域结构化 {@code COMPACTION} 摘要节点。
     */
    public void recordCommittedExchange(
            String sessionId,
            Long ownerUserId,
            String turnId,
            String question,
            String publishedReply,
            String thinking,
            String contextText,
            Integer durationMs) {
        if (nodeStore == null || sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return;
        }
        String sid = sessionId.strip();
        String parentId = nodeStore.findHeadNodeId(sid, ownerUserId).orElse(null);

        String userNodeId = newNodeId();
        Map<String, Object> userDisplay = new LinkedHashMap<>();
        userDisplay.put("role", "user");
        userDisplay.put("content", question == null ? "" : question);
        if (contextText != null && !contextText.isBlank()) {
            userDisplay.put("contextText", contextText);
        }
        SessionNode userNode = new SessionNode(
                userNodeId, sid, parentId, ownerUserId, turnId,
                NodeType.USER, Visibility.COMMITTED,
                toJson(userDisplay), question == null ? "" : question,
                estimateTokens(question), null, null, LocalDateTime.now());
        nodeStore.append(userNode);

        String assistantNodeId = newNodeId();
        Map<String, Object> assistantDisplay = new LinkedHashMap<>();
        assistantDisplay.put("role", "assistant");
        assistantDisplay.put("content", publishedReply == null ? "" : publishedReply);
        if (thinking != null && !thinking.isBlank()) {
            assistantDisplay.put("thinking", thinking);
        }
        String cleanLlmReply = stripSourceListSection(publishedReply);
        SessionNode assistantNode = new SessionNode(
                assistantNodeId, sid, userNodeId, ownerUserId, turnId,
                NodeType.ASSISTANT, Visibility.COMMITTED,
                toJson(assistantDisplay), cleanLlmReply,
                estimateTokens(cleanLlmReply), durationMs, null, LocalDateTime.now());
        nodeStore.append(assistantNode);

        compactIfNeeded(sid, ownerUserId, turnId);
    }

    /**
     * 记录一次失败/超时/审稿驳回的尝试为 {@link Visibility#QUARANTINED} 旁枝节点：
     * 完整留痕供审计，但不移动会话活动头指针，前序已核实上下文毫发无损。
     */
    public void recordQuarantinedAttempt(
            String sessionId,
            Long ownerUserId,
            String turnId,
            String status,
            String reason,
            String draftPreview,
            long elapsedMs) {
        if (nodeStore == null || sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return;
        }
        String sid = sessionId.strip();
        String parentId = nodeStore.findHeadNodeId(sid, ownerUserId).orElse(null);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", status == null ? "failed" : status);
        payload.put("reason", reason == null ? "" : reason);
        if (draftPreview != null && !draftPreview.isBlank()) {
            payload.put("draftPreview", draftPreview.length() > 800 ? draftPreview.substring(0, 800) + "…" : draftPreview);
        }
        SessionNode attemptNode = new SessionNode(
                newNodeId(), sid, parentId, ownerUserId, turnId,
                NodeType.ATTEMPT, Visibility.QUARANTINED,
                toJson(payload), "", 0, (int) Math.min(Integer.MAX_VALUE, Math.max(0L, elapsedMs)),
                null, LocalDateTime.now());
        nodeStore.append(attemptNode);
    }

    /**
     * 当活跃窗口字符数超过 {@code compactionTriggerChars} 且节点数足够多时，
     * 将早期轮次浓缩为垂直领域结构化 {@link NodeType#COMPACTION} 节点写入会话树。
     */
    public boolean compactIfNeeded(String sessionId, Long ownerUserId, String turnId) {
        List<SessionNode> active = activeCommittedWindow(sessionId, ownerUserId);
        if (active.size() <= retainRecentNodes) {
            return false;
        }
        int totalChars = active.stream()
                .mapToInt(n -> n.llmText() == null ? 0 : n.llmText().length())
                .sum();
        if (totalChars <= compactionTriggerChars) {
            return false;
        }
        int compactCount = active.size() - retainRecentNodes;
        List<SessionNode> toCompact = active.subList(0, compactCount);
        String summaryText = buildDomainCompactionSummary(toCompact);
        String headId = nodeStore.findHeadNodeId(sessionId, ownerUserId).orElse(null);

        Map<String, Object> display = new LinkedHashMap<>();
        display.put("compactedNodes", compactCount);
        display.put("originalChars", totalChars);
        display.put("summary", summaryText);

        // 追加为最新节点的压缩检查点；之后最近保留轮次仍以摘要带入，防止重复全量加载早期文本
        StringBuilder fullSummary = new StringBuilder(summaryText);
        List<SessionNode> recent = active.subList(compactCount, active.size());
        fullSummary.append("\n近期关键上下文：\n");
        for (SessionNode r : recent) {
            String txt = sanitizeHistoricalText(r.llmText());
            if (!txt.isBlank()) {
                String tag = r.nodeType() == NodeType.USER ? "用户" : "助手";
                fullSummary.append("- ").append(tag).append("：")
                        .append(txt.length() > 300 ? txt.substring(0, 300) + "…" : txt)
                        .append('\n');
            }
        }
        String compactText = fullSummary.toString();
        SessionNode compactionNode = new SessionNode(
                newNodeId(), sessionId, headId, ownerUserId, turnId,
                NodeType.COMPACTION, Visibility.COMMITTED,
                toJson(display), compactText, estimateTokens(compactText),
                null, null, LocalDateTime.now());
        nodeStore.append(compactionNode);
        log.info("[session-compaction] sessionId={}, compactedNodes={}, originalChars={}, compactChars={}",
                sessionId, compactCount, totalChars, compactText.length());
        return true;
    }

    /** 检查当前会话分支是否已有树状已提交历史（包括 Fork 继承的祖先历史）。 */
    public boolean hasCommittedHistory(String sessionId, Long ownerUserId) {
        return !activeCommittedWindow(sessionId, ownerUserId).isEmpty();
    }

    /** 从分支路径提取最近一个 COMMITTED COMPACTION 节点之后的全部 COMMITTED 节点。 */
    List<SessionNode> activeCommittedWindow(String sessionId, Long ownerUserId) {
        if (nodeStore == null || sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return List.of();
        }
        List<SessionNode> path = nodeStore.findBranchPath(sessionId.strip(), ownerUserId);
        if (path.isEmpty()) {
            return List.of();
        }
        List<SessionNode> committed = path.stream()
                .filter(n -> n.visibility() == Visibility.COMMITTED)
                .toList();
        if (committed.isEmpty()) {
            return List.of();
        }
        int lastCompactionIdx = -1;
        for (int i = committed.size() - 1; i >= 0; i--) {
            if (committed.get(i).nodeType() == NodeType.COMPACTION) {
                lastCompactionIdx = i;
                break;
            }
        }
        return lastCompactionIdx >= 0 ? committed.subList(lastCompactionIdx, committed.size()) : committed;
    }

    /**
     * 垂直领域结构化 Compaction 构造器：提取锁定实体、报告文件引用、已核实要点与明确缺失项。
     */
    static String buildDomainCompactionSummary(List<SessionNode> nodes) {
        Set<String> entities = new LinkedHashSet<>();
        Set<String> reports = new LinkedHashSet<>();
        List<String> facts = new ArrayList<>();
        List<String> gaps = new ArrayList<>();

        for (SessionNode n : nodes) {
            String text = sanitizeHistoricalText(n.llmText());
            if (text.isBlank()) continue;

            Matcher em = ENTITY_ID_PATTERN.matcher(text);
            while (em.find() && entities.size() < 20) {
                entities.add(em.group());
            }
            Matcher rm = REPORT_FILE_PATTERN.matcher(text);
            while (rm.find() && reports.size() < 10) {
                reports.add(rm.group());
            }
            if (n.nodeType() == NodeType.ASSISTANT) {
                String snippet = firstSentence(text, 160);
                if (!snippet.isBlank() && facts.size() < 6) {
                    facts.add(snippet);
                }
                if ((text.contains("缺少") || text.contains("未查询到") || text.contains("无法核实") || text.contains("历史存档"))
                        && gaps.size() < 4) {
                    gaps.add(snippet);
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("【会话阶段性压缩摘要】\n");
        sb.append("- locked_entities: ").append(entities.isEmpty() ? "无显式 ID" : String.join(", ", entities)).append('\n');
        if (!reports.isEmpty()) {
            sb.append("- report_refs: ").append(String.join(", ", reports)).append('\n');
        }
        if (!facts.isEmpty()) {
            sb.append("- verified_facts:\n");
            for (String f : facts) {
                sb.append("  * ").append(f).append('\n');
            }
        }
        if (!gaps.isEmpty()) {
            sb.append("- open_gaps_or_caveats:\n");
            for (String g : gaps) {
                sb.append("  * ").append(g).append('\n');
            }
        }
        return sb.toString();
    }

    /** 剥离历史助手回复中的 [R#]/[K#] 编号，防止历史编号在下一轮被模型误当作本轮有效证据。 */
    static String sanitizeHistoricalText(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String withoutSources = stripSourceListSection(raw);
        return HISTORICAL_CITATION.matcher(withoutSources).replaceAll("(历史参考)");
    }

    private static String stripSourceListSection(String text) {
        if (text == null) return "";
        int idx = text.indexOf(EVIDENCE_LIST_MARKER);
        return idx >= 0 ? text.substring(0, idx).stripTrailing() : text;
    }

    private static String firstSentence(String text, int maxChars) {
        String singleLine = text.replaceAll("\\s+", " ").strip();
        return singleLine.length() <= maxChars ? singleLine : singleLine.substring(0, maxChars) + "…";
    }

    private static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        return Math.max(1, text.length() / 2);
    }

    private static String newNodeId() {
        return "node_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "{}";
        }
    }
}
