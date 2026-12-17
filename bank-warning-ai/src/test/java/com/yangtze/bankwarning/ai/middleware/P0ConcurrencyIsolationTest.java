package com.yangtze.bankwarning.ai.middleware;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.controller.WorkbenchController;
import com.yangtze.bankwarning.ai.service.PdfService;
import com.yangtze.bankwarning.ai.tool.PdfTools;
import com.yangtze.bankwarning.ai.workflow.WorkbenchOrchestratorService;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@DisplayName("P0 并发会话隔离与安全边界回归测试")
class P0ConcurrencyIsolationTest {

    @Test
    @DisplayName("多用户并发触发 ReasoningTraceMiddleware 时日志严格按 userId 隔离，互不串台且互不清空")
    void reasoningTraceIsIsolatedAcrossConcurrentUsers() throws Exception {
        ReasoningTraceMiddleware middleware = new ReasoningTraceMiddleware();
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("ChatAgent");

        int userCount = 10;
        int roundsPerUser = 5;
        ExecutorService pool = Executors.newFixedThreadPool(userCount);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int u = 1; u <= userCount; u++) {
                final long userId = u;
                futures.add(pool.submit(() -> {
                    startGate.await(5, TimeUnit.SECONDS);
                    for (int r = 0; r < roundsPerUser; r++) {
                        String callId = "call-u" + userId + "-r" + r;
                        String secretMarker = "SECRET_USER_" + userId + "_ROUND_" + r;

                        RuntimeContext ctx = RuntimeContext.builder()
                                .sessionId("sess-" + userId)
                                .userId(String.valueOf(userId))
                                .put(AiCaller.class, AiCaller.forUser(userId))
                                .build();

                        ToolUseBlock useBlock = ToolUseBlock.builder()
                                .id(callId)
                                .name("query_risk_data")
                                .input(Map.of("marker", secretMarker))
                                .build();
                        ActingInput input = mock(ActingInput.class);
                        when(input.toolCalls()).thenReturn(List.of(useBlock));

                        ToolResultTextDeltaEvent delta = mock(ToolResultTextDeltaEvent.class);
                        when(delta.getToolCallId()).thenReturn(callId);
                        when(delta.getDelta()).thenReturn("RESULT:" + secretMarker);

                        ToolResultEndEvent end = mock(ToolResultEndEvent.class);
                        when(end.getToolCallId()).thenReturn(callId);

                        middleware.onActing(agent, ctx, input, in -> Flux.<AgentEvent>just(delta, end))
                                .collectList()
                                .block();
                    }
                    return null;
                }));
            }

            startGate.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        // 校验每个用户只看到自己的 2 * roundsPerUser 条日志（action + result），绝对不包含其他用户的 marker
        for (long userId = 1; userId <= userCount; userId++) {
            List<ReasoningTraceMiddleware.ThoughtLogEntry> entries = middleware.getLogForUser(userId);
            assertEquals(roundsPerUser * 2, entries.size(), "用户 " + userId + " 日志条数应精确匹配");
            String expectedPrefix = "SECRET_USER_" + userId + "_";
            for (var entry : entries) {
                assertTrue(entry.getContent().contains(expectedPrefix),
                        "用户 " + userId + " 读到了不属于自己的日志: " + entry.getContent());
                assertEquals("sess-" + userId, entry.getSessionId());
            }
        }

        // 用户 1 清空自己的日志，不能影响用户 2
        middleware.clearLogForUser(1L);
        assertTrue(middleware.getLogForUser(1L).isEmpty());
        assertEquals(roundsPerUser * 2, middleware.getLogForUser(2L).size());

        // fail-closed：null 用户永远返回空
        assertTrue(middleware.getLogForUser(null).isEmpty());
    }

    @Test
    @DisplayName("未认证/匿名上下文不写入 ReasoningTraceMiddleware，单用户条数受上限约束")
    void anonymousIsIgnoredAndPerUserLogIsBounded() {
        ReasoningTraceMiddleware middleware = new ReasoningTraceMiddleware();
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("ChatAgent");

        // 匿名调用不应写入任何记录
        ActingInput anonInput = mock(ActingInput.class);
        when(anonInput.toolCalls()).thenReturn(List.of(
                ToolUseBlock.builder().id("c-anon").name("tool").input(Map.of()).build()));
        RuntimeContext anonCtx = RuntimeContext.builder()
                .put(AiCaller.class, AiCaller.anonymous())
                .build();
        middleware.onActing(agent, anonCtx, anonInput, in -> Flux.empty()).collectList().block();
        assertTrue(middleware.getLogForUser(null).isEmpty());

        // 超过单用户上限时自动淘汰最老记录，防止内存泄漏
        RuntimeContext ctx = RuntimeContext.builder()
                .userId("42")
                .put(AiCaller.class, AiCaller.forUser(42L))
                .build();
        int totalWrites = ReasoningTraceMiddleware.MAX_ENTRIES_PER_USER + 25;
        for (int i = 0; i < totalWrites; i++) {
            ActingInput input = mock(ActingInput.class);
            when(input.toolCalls()).thenReturn(List.of(
                    ToolUseBlock.builder().id("c-" + i).name("t").input(Map.of("i", i)).build()));
            middleware.onActing(agent, ctx, input, in -> Flux.empty()).collectList().block();
        }
        List<ReasoningTraceMiddleware.ThoughtLogEntry> entries = middleware.getLogForUser(42L);
        assertEquals(ReasoningTraceMiddleware.MAX_ENTRIES_PER_USER, entries.size());
    }

    @Test
    @DisplayName("PdfTools 未认证或匿名调用时 fail-closed 直接拒绝，不触达 PdfService")
    void pdfToolsRejectsUnauthenticatedCaller() {
        PdfService pdfService = mock(PdfService.class);
        PdfTools tools = new PdfTools(pdfService);

        String nullRes = tools.processPdf("pdf", "extract_text.py", "/tmp/a.pdf", null);
        assertEquals(AiCaller.ANONYMOUS_MESSAGE, nullRes);

        String anonRes = tools.processPdf("pdf", "extract_text.py", "/tmp/a.pdf", AiCaller.anonymous());
        assertEquals(AiCaller.ANONYMOUS_MESSAGE, anonRes);

        verifyNoInteractions(pdfService);

        when(pdfService.processPdf(anyString(), anyString(), anyString()))
                .thenReturn(Map.of("success", true, "content", "ok-content"));
        String authedRes = tools.processPdf("pdf", "extract_text.py", "/tmp/a.pdf", AiCaller.forUser(7L));
        assertEquals("ok-content", authedRes);
        verify(pdfService, times(1)).processPdf("pdf", "extract_text.py", "/tmp/a.pdf");
    }

    @Test
    @DisplayName("遗留 Workbench 接口与服务默认关闭（需显式开启 app.ai.workbench.enabled=true）")
    void workbenchEndpointsAreDisabledByDefault() {
        ConditionalOnProperty ctrlAnn = WorkbenchController.class.getAnnotation(ConditionalOnProperty.class);
        assertNotNull(ctrlAnn, "WorkbenchController 必须受 @ConditionalOnProperty 保护");
        assertArrayEquals(new String[]{"app.ai.workbench.enabled"}, ctrlAnn.name());
        assertEquals("true", ctrlAnn.havingValue());
        assertFalse(ctrlAnn.matchIfMissing());

        ConditionalOnProperty svcAnn = WorkbenchOrchestratorService.class.getAnnotation(ConditionalOnProperty.class);
        assertNotNull(svcAnn, "WorkbenchOrchestratorService 必须受 @ConditionalOnProperty 保护");
        assertArrayEquals(new String[]{"app.ai.workbench.enabled"}, svcAnn.name());
        assertEquals("true", svcAnn.havingValue());
        assertFalse(svcAnn.matchIfMissing());
    }
}
