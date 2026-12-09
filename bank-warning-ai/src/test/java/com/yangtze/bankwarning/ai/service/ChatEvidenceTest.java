package com.yangtze.bankwarning.ai.service;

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

        Model model = reviewModel("PASS");
        String answer = turn.review(model, "什么等级？", "", "断面 B 的存储等级为 4。[R1]").block();
        assertNotNull(answer);
        assertTrue(answer.contains("- [R1] 任务 A · 断面 B"));
        assertFalse(answer.contains("断面 C"));

        Model unused = mock(Model.class);
        assertFalse(turn.review(unused, "什么等级？", "", "见 [R9]").block().contains("[R9]"));
        verifyNoInteractions(unused);
    }

    @Test
    void failsClosedOnNegativeVerdictAndSkipsReviewForOrdinaryReplies() {
        ChatEvidence turn = new ChatEvidence();
        String draft = "这段岸坡冲刷超过 0.2 米就一定是高风险。";
        assertFalse(turn.review(reviewModel("FAIL"), "怎么判定？", "", draft).block().contains(draft));

        Model unused = mock(Model.class);
        assertEquals("你好。", turn.review(unused, "你好", "", "你好。").block());
        verifyNoInteractions(unused);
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
