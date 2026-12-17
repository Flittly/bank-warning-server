package com.yangtze.bankwarning.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.tool.KnowledgeQueryTool;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatEvidenceTest {
    private final ChatPolicyModel policy = new ChatPolicyModel(new ObjectMapper());
    @Test
    void realToolkitInjectsEvidenceAndSharesTraceAndBudget() {
        KnowledgeService knowledge = mock(KnowledgeService.class);
        ChatEvidence turn = new ChatEvidence();
        AiCaller caller = AiCaller.forUser(19);
        when(knowledge.retrieveDetailed(anyString(), eq(KnowledgeService.Scenario.TOOL),
                same(caller), isNull(), eq(turn.traceId())))
                .thenReturn(new KnowledgeService.RetrieveResult(List.of(), null));
        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new KnowledgeQueryTool(knowledge));
        RuntimeContext ctx = RuntimeContext.builder()
                .put(AiCaller.class, caller).put(ChatEvidence.class, turn).build();

        assertTrue(query(toolkit, ctx, "断面评分").contains("未找到"));
        assertTrue(query(toolkit, ctx, " 断面评分 ").contains("本轮已执行"));
        assertTrue(query(toolkit, ctx, "适用范围").contains("未找到"));
        assertTrue(query(toolkit, ctx, "复核条款").contains("未找到"));
        assertTrue(query(toolkit, ctx, "另一种说法").contains("上限"));
        verify(knowledge, times(3)).retrieveDetailed(anyString(), eq(KnowledgeService.Scenario.TOOL),
                same(caller), isNull(), eq(turn.traceId()));
    }

    @Test
    void reviewedAnswerListsOnlyItsSourcesAndRejectsUnknownIds() {
        ChatEvidence turn = new ChatEvidence();
        String source = turn.risk("task/section", "任务 A · 断面 B", "等级 4");
        assertEquals(source, turn.risk("task/section", "任务 A · 断面 B", "等级 4"));
        turn.risk("other", "断面 C", "等级 2");

        Model model = reviewModel("{\"status\":\"PASS\"}");
        String answer = review(turn, model, false, "断面 B 的存储等级为 4。[R1]").text();
        assertNotNull(answer);
        assertTrue(answer.contains("- [R1] 任务 A · 断面 B"));
        assertFalse(answer.contains("断面 C"));

        Model unused = mock(Model.class);
        assertEquals("unknown-citation", review(turn, unused, false, "见 [R9]").status());
        verifyNoInteractions(unused);
    }

    @Test
    void failsClosedOnNegativeVerdictAndSkipsReviewForOrdinaryReplies() {
        ChatEvidence turn = new ChatEvidence();
        String draft = "这段岸坡冲刷超过 0.2 米就一定是高风险。";
        assertEquals("insufficient-evidence", review(turn, reviewModel("{\"status\":\"PASS\"}"), false, draft).status());
        assertEquals("insufficient-evidence", review(turn, reviewModel("{\"status\":\"FAIL\"}"), false, draft).status());
        assertEquals("insufficient-evidence", review(turn, reviewModel("{\"status\":\"CLEAR\"}"), true,
                "该断面在此次评估中的风险等级是 4 级。").status());
        assertEquals("review-unavailable", review(turn, reviewModel("PASS。"), false, draft).status());

        Model unused = mock(Model.class);
        assertEquals("冲积平原可由河流沉积物长期堆积形成。", review(turn, unused, true,
                "冲积平原可由河流沉积物长期堆积形成。").text());
        String intro = "你好！我是长江岸段风险预警平台的 AI 助手：\n1. 查询断面与岸段的风险等级\n2. 解答水文与地质知识";
        assertEquals(intro, review(turn, unused, true, intro).text());
        verifyNoInteractions(unused);
    }

    @Test
    void toleratesThinkingTagsMarkdownFencesAndStructuralHeadingInPartialReview() {
        ChatEvidence evidence = new ChatEvidence();
        evidence.risk("t/s", "任务 T · 断面 S", "等级 4");
        Model fencedModel = reviewModel("<think>核对引用 R1...</think>\r\n```json\r\n{\"status\":\"PARTIAL\",\"approvedLines\":[1,2]}\r\n```");
        String draft = "### 断面评估结论\n该断面风险等级为 4。[R1]\n该处必须立即封航抢险。";
        var reviewed = review(evidence, fencedModel, false, draft);
        assertEquals("partial", reviewed.status());
        assertTrue(reviewed.text().contains("### 断面评估结论"));
        assertTrue(reviewed.text().contains("风险等级为 4。[R1]"));
        assertFalse(reviewed.text().contains("封航抢险"));
    }

    @Test
    void generalRouteStillAuditsUnexpectedSpecificClaimsAndPartialReviewCannotWriteAReport() {
        ChatEvidence evidence = new ChatEvidence();
        evidence.risk("t/s", "任务 T · 断面 S", "等级 4");
        String draft = "该断面风险等级为 4。[R1]\n<!--REPORT-->\n它一定需要抢险。";
        var reviewed = review(evidence, reviewModel("{\"status\":\"PARTIAL\",\"approvedLines\":[1]}"), true, draft);
        assertTrue(reviewed.text().contains("风险等级为 4"));
        assertFalse(reviewed.text().contains("需要抢险"));
        assertFalse(reviewed.reportReady());
        assertEquals("review-invalid", review(evidence, reviewModel(
                "{\"status\":\"PARTIAL\",\"approvedLines\":[3]}"), true, draft).status());
    }

    private ChatEvidence.Review review(ChatEvidence evidence, Model model, boolean general, String answer) {
        ChatBudget.Turn turn = mock(ChatBudget.Turn.class);
        when(turn.reserve(anyLong())).thenReturn(mock(ChatBudget.Reservation.class));
        return evidence.review(policy, model, general, "任务上下文", answer, turn).block();
    }

    private static String query(Toolkit toolkit, RuntimeContext ctx, String query) {
        Map<String, Object> input = Map.of("query", query);
        var call = ToolUseBlock.builder().id(query).name("query_knowledge").input(input).build();
        var result = toolkit.getTool("query_knowledge").callAsync(ToolCallParam.builder()
                .toolUseBlock(call).input(input).runtimeContext(ctx).build()).block();
        return ((TextBlock) result.getOutput().getFirst()).getText();
    }

    private static Model reviewModel(String verdict) {
        Model model = mock(Model.class);
        when(model.getModelName()).thenReturn("test-reviewer");
        when(model.stream(anyList(), any(), any())).thenReturn(Flux.just(ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(verdict).build())).finishReason("stop").build()));
        return model;
    }
}
