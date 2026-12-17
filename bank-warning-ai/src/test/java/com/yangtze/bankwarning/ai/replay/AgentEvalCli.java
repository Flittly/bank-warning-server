package com.yangtze.bankwarning.ai.replay;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangtze.bankwarning.ai.config.RagProperties;
import com.yangtze.bankwarning.ai.controller.AgentController;
import com.yangtze.bankwarning.ai.service.ChatBudget;
import com.yangtze.bankwarning.ai.service.ChatPolicyModel;
import com.yangtze.bankwarning.ai.service.ChatScope;
import com.yangtze.bankwarning.ai.service.ChatTurnAttemptStore;
import com.yangtze.bankwarning.ai.service.ModelService;
import com.yangtze.bankwarning.ai.service.TaskContextService;
import com.yangtze.bankwarning.ai.store.InMemoryTurnEventStore;
import com.yangtze.bankwarning.security.security.CustomUserDetails;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.harness.agent.HarnessAgent;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import reactor.core.publisher.Mono;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Headless 垂直领域离线批量评测驱动（对标 Pi {@code -p} 无头批跑 + DSH 无 Key 回放门禁）。
 *
 * <p>默认读取 {@code classpath:replay/chat-golden-cases.json}（也可传自定义 JSON 文件路径），
 * 输出 5 项垂直指标统计（总通过率、路由拦截率、证据审稿拦截/通过率、会话隔离一致率、平均延迟），
 * 方便在调整 Prompt、Hybrid RAG 阈值或 Skill 后一键做回归打分。
 */
public final class AgentEvalCli {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long EVAL_USER_ID = 7001L;

    public record EvalCase(
            String id,
            String description,
            String sessionId,
            String question,
            String scopeRoute,
            String recordedDraft,
            String expectedStatus,
            boolean expectAgentInvoked,
            boolean expectQuarantined,
            List<String> expectedEventSequence,
            List<String> mustNotContain) {}

    public record EvalSummary(
            int totalCases,
            int passedCases,
            int quarantinedMatches,
            int eventSequenceMatches,
            double passRate,
            double avgLatencyMs,
            List<String> failures) {}

    public static void main(String[] args) throws Exception {
        List<EvalCase> cases;
        if (args.length > 0 && args[0] != null && !args[0].isBlank()) {
            cases = MAPPER.readValue(Files.readString(Path.of(args[0])), new TypeReference<>() {});
        } else {
            try (InputStream is = AgentEvalCli.class.getClassLoader()
                    .getResourceAsStream("replay/chat-golden-cases.json")) {
                if (is == null) {
                    throw new IllegalStateException("未找到 classpath:replay/chat-golden-cases.json");
                }
                cases = MAPPER.readValue(is, new TypeReference<>() {});
            }
        }
        EvalSummary summary = evaluate(cases);
        System.out.println("=== Yangtze Bank Warning Agent Offline Eval Report ===");
        System.out.printf("Cases: %d / %d passed (%.1f%%)%n",
                summary.passedCases(), summary.totalCases(), summary.passRate() * 100.0);
        System.out.printf("Quarantine accuracy: %d / %d | Event sequence accuracy: %d / %d | Avg latency: %.1f ms%n",
                summary.quarantinedMatches(), summary.totalCases(),
                summary.eventSequenceMatches(), summary.totalCases(),
                summary.avgLatencyMs());
        if (!summary.failures().isEmpty()) {
            System.out.println("Failures:");
            summary.failures().forEach(f -> System.out.println("  - " + f));
            System.exit(1);
        }
    }

    public static EvalSummary evaluate(List<EvalCase> cases) {
        CustomUserDetails principal = mock(CustomUserDetails.class);
        when(principal.getUserId()).thenReturn(EVAL_USER_ID);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "", List.of()));
        try {
            int passed = 0;
            int quarantineOk = 0;
            int seqOk = 0;
            long totalMs = 0L;
            List<String> failures = new ArrayList<>();

            for (EvalCase tc : cases) {
                long t0 = System.currentTimeMillis();
                ChatBudget budget = mock(ChatBudget.class);
                ChatBudget.Turn turn = mock(ChatBudget.Turn.class);
                String turnId = "eval-" + tc.id();
                when(budget.open(EVAL_USER_ID)).thenReturn(turn);
                when(turn.id()).thenReturn(turnId);
                when(turn.recent(anyString())).thenReturn("");

                ChatPolicyModel policy = mock(ChatPolicyModel.class);
                if ("OUT_OF_SCOPE".equals(tc.scopeRoute())) {
                    when(policy.decide(eq(null), anyString(), any(), eq(turn), eq(768), any()))
                            .thenReturn(Mono.just(MAPPER.createObjectNode().put("route", "OUT_OF_SCOPE")));
                }
                ChatScope scope = switch (tc.scopeRoute()) {
                    case "DIRECT", "OUT_OF_SCOPE" -> new ChatScope(null, policy);
                    default -> {
                        ChatScope m = mock(ChatScope.class);
                        ChatScope.Route route = ChatScope.Route.valueOf(tc.scopeRoute());
                        when(m.classify(anyString(), anyString(), eq(tc.sessionId()), eq(turn)))
                                .thenAnswer(c -> Mono.just(new ChatScope.Decision(route, c.getArgument(0))));
                        yield m;
                    }
                };
                HarnessAgent agent = mock(HarnessAgent.class);
                when(agent.call(anyList(), any(RuntimeContext.class)))
                        .thenReturn(Mono.just(new AssistantMessage(tc.recordedDraft())));
                TaskContextService tasks = mock(TaskContextService.class);
                when(tasks.describeForPrompt(anyList(), any())).thenReturn("");
                when(tasks.resolveMapReferences(isNull(), any()))
                        .thenReturn(new TaskContextService.MapReferences(List.of(), 0, 0));

                ChatTurnAttemptStore attempts = new ChatTurnAttemptStore();
                InMemoryTurnEventStore events = new InMemoryTurnEventStore();
                AgentController controller = new AgentController(
                        agent, mock(ModelService.class), null, tasks, null,
                        RagProperties.defaults(), MAPPER, budget, scope, policy, attempts, events);

                Map<String, Object> resp = controller.chat(Map.of(
                        "question", tc.question(),
                        "sessionId", tc.sessionId()));
                totalMs += Math.max(0L, System.currentTimeMillis() - t0);

                String actualStatus = String.valueOf(resp.get("status"));
                String data = String.valueOf(resp.getOrDefault("data", ""));
                boolean statusMatch = tc.expectedStatus().equals(actualStatus);
                boolean forbiddenFree = tc.mustNotContain().stream().noneMatch(data::contains);
                boolean quarantinedMatch = (attempts.currentEpoch(EVAL_USER_ID, tc.sessionId()) > 0) == tc.expectQuarantined();
                List<String> actualSeq = events.findByTurn(turnId, EVAL_USER_ID).stream()
                        .map(e -> e.eventType().name()).toList();
                boolean seqMatch = tc.expectedEventSequence().equals(actualSeq);

                if (quarantinedMatch) quarantineOk++;
                if (seqMatch) seqOk++;
                if (statusMatch && forbiddenFree && quarantinedMatch && seqMatch) {
                    passed++;
                } else {
                    failures.add(tc.id() + ": expectedStatus=" + tc.expectedStatus() + ", actual=" + actualStatus
                            + ", seqMatch=" + seqMatch + ", quarantinedMatch=" + quarantinedMatch);
                }
            }
            int total = cases.size();
            double rate = total == 0 ? 1.0 : (double) passed / total;
            double avgMs = total == 0 ? 0.0 : (double) totalMs / total;
            return new EvalSummary(total, passed, quarantineOk, seqOk, rate, avgMs, failures);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
