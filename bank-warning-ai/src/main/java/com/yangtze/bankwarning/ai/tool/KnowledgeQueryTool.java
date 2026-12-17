package com.yangtze.bankwarning.ai.tool;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.service.ChatEvidence;
import com.yangtze.bankwarning.ai.service.KnowledgeService;
import com.yangtze.bankwarning.ai.service.KnowledgeUnavailableException;
import com.yangtze.bankwarning.ai.service.SourceCitation;
import com.yangtze.bankwarning.ai.store.RagEmptyReason;
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.ai.store.TurnEventStore;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

@SuppressWarnings({"deprecation", "removal"})
public class KnowledgeQueryTool {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeQueryTool.class);

    private final KnowledgeService knowledgeService;

    public KnowledgeQueryTool(KnowledgeService knowledgeService) {
        this.knowledgeService = knowledgeService;
    }

    /**
     * 身份参数 {@code caller} 与事件收集器 {@code collector} 故意不加 {@code @ToolParam}：
     * 框架按类型从 RuntimeContext 注入，模型既看不见也改不了。
     * 工具方法不抛异常打断 ReAct 循环，而是把不可用原因作为文本回给模型。
     */
    @Tool(name = "query_knowledge", description = "查询水利工程法规、规范、术语和平台判定口径。结合上文把对象、条件和版本写进查询；仅在需要依据时调用，取证不足时按缺项补查。")
    public String queryKnowledge(
            @ToolParam(name = "query", description = "知识查询问题描述") String query,
            AiCaller caller, ChatEvidence evidence, TurnEventStore.TurnEventCollector collector) {
        if (query == null || query.isBlank()) {
            return "请提供包含明确对象或待核实事项的查询。";
        }
        String cleaned = query.strip().replaceAll("[\\s\\p{Z}]+", " ");
        return evidence == null ? retrieve(cleaned, caller, null, collector)
                : evidence.lookup(ChatEvidence.Kind.K, cleaned, () -> retrieve(cleaned, caller, evidence, collector));
    }

    /** 兼容既有单测的三参重载（不注册为 @Tool）。 */
    public String queryKnowledge(String query, AiCaller caller, ChatEvidence evidence) {
        return queryKnowledge(query, caller, evidence, null);
    }

    private String retrieve(String query, AiCaller caller, ChatEvidence evidence,
                            TurnEventStore.TurnEventCollector collector) {
        log.info("[tool] querying knowledge: {}", query);
        String ragTraceId = evidence == null ? (collector == null ? null : collector.turnId()) : evidence.traceId();
        try {
            // 阶段 5：拿「空返回原因」。只说「没找到」会把「被门槛切了」和「库里没有」
            // 说成同一句话，而这两种情况用户该做的事完全不同（换个问法 vs 补资料）。
            KnowledgeService.RetrieveResult result = knowledgeService.retrieveDetailed(
                    query, KnowledgeService.Scenario.TOOL, caller, null, ragTraceId);
            emitRagEvent(collector, ragTraceId, query,
                    result.docs() == null ? 0 : result.docs().size(),
                    result.emptyReason() == null ? "" : result.emptyReason(),
                    "");
            if (result.isEmpty()) {
                String why = RagEmptyReason.messageOf(result.emptyReason());
                String detail = why.isBlank() ? "" : "（" + why + "）";
                return "本次查询未找到与「" + query + "」相关的知识" + detail
                        + "。可结合缺项改写查询，或说明目前无法从知识库核实。";
            }
            // 阶段 4：编号 + 来源 + 契约三件套。只给正文，模型既说不出出处，也无从判断
            // 「这条到底是不是用户问的那份文件」。
            return evidence == null ? SourceCitation.render(result.docs()) + SourceCitation.RULE
                    : evidence.knowledge(result.docs());
        } catch (KnowledgeUnavailableException e) {
            log.warn("[tool] 知识库不可用（{}）: {}", e.reason(), e.getMessage());
            emitRagEvent(collector, ragTraceId, query, 0, "", e.reason().name());
            return "知识库当前不可用（" + e.reason() + "）：" + e.getMessage()
                    + "。请如实告知用户当前无法查证，不要编造规范条文或指标依据。";
        }
    }

    private static void emitRagEvent(TurnEventStore.TurnEventCollector collector,
                                     String ragTraceId, String query, int hits,
                                     String emptyReason, String unavailableReason) {
        if (collector == null) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ragTraceId", ragTraceId == null ? "" : ragTraceId);
        payload.put("query", query);
        payload.put("hits", hits);
        if (!emptyReason.isEmpty()) {
            payload.put("emptyReason", emptyReason);
        }
        if (!unavailableReason.isEmpty()) {
            payload.put("unavailableReason", unavailableReason);
        }
        collector.emit(TurnEvent.Type.RAG_RETRIEVED, payload);
    }
}
