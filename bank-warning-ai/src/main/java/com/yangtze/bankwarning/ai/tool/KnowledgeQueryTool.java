package com.yangtze.bankwarning.ai.tool;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.service.ChatEvidence;
import com.yangtze.bankwarning.ai.service.KnowledgeService;
import com.yangtze.bankwarning.ai.service.KnowledgeUnavailableException;
import com.yangtze.bankwarning.ai.service.SourceCitation;
import com.yangtze.bankwarning.ai.store.RagEmptyReason;
import io.agentscope.core.rag.model.Document;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@SuppressWarnings({"deprecation", "removal"})
public class KnowledgeQueryTool {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeQueryTool.class);

    private final KnowledgeService knowledgeService;

    public KnowledgeQueryTool(KnowledgeService knowledgeService) {
        this.knowledgeService = knowledgeService;
    }

    /**
     * 身份参数 {@code caller} 故意不加 {@code @ToolParam}：框架按类型从
     * RuntimeContext 注入，模型既看不见也改不了（见 AiCaller 的说明）。
     * 工具方法不抛异常打断 ReAct 循环，而是把不可用原因作为文本回给模型。
     */
    @Tool(name = "query_knowledge", description = "查询水利工程法规、规范、术语和平台判定口径。结合上文把对象、条件和版本写进查询；仅在需要依据时调用，取证不足时按缺项补查。")
    public String queryKnowledge(
            @ToolParam(name = "query", description = "知识查询问题描述") String query,
            AiCaller caller, ChatEvidence evidence) {
        if (query == null || query.isBlank()) {
            return "请提供包含明确对象或待核实事项的查询。";
        }
        String cleaned = query.strip().replaceAll("[\\s\\p{Z}]+", " ");
        return evidence == null ? retrieve(cleaned, caller, null)
                : evidence.lookup(ChatEvidence.Kind.K, cleaned, () -> retrieve(cleaned, caller, evidence));
    }

    private String retrieve(String query, AiCaller caller, ChatEvidence evidence) {
        log.info("[tool] querying knowledge: {}", query);
        try {
            // 阶段 5：拿「空返回原因」。只说「没找到」会把「被门槛切了」和「库里没有」
            // 说成同一句话，而这两种情况用户该做的事完全不同（换个问法 vs 补资料）。
            KnowledgeService.RetrieveResult result = knowledgeService.retrieveDetailed(
                    query, KnowledgeService.Scenario.TOOL, caller, null, evidence == null ? null : evidence.traceId());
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
            return "知识库当前不可用（" + e.reason() + "）：" + e.getMessage()
                    + "。请如实告知用户当前无法查证，不要编造规范条文或指标依据。";
        }
    }
}
