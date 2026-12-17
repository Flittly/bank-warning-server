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
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.security.security.CustomUserDetails;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Mono;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P2 零 Token 离线回放回归测试套件（Golden Fixtures）。
 *
 * <p>从 {@code classpath:replay/chat-golden-cases.json} 读取脱敏录播用例，
 * 不依赖任何真实 DeepSeek / DashScope API Key，真实执行
 * {@code AgentController + ChatScope + ChatEvidence + ChatTurnAttemptStore + TurnEventStore}
 * 全链路并断言路由、审稿拦截、会话代际隔离与 Turn 级事实事件序列。
 */
@DisplayName("P2 零 Token 离线回放与 Turn 级事件日志回归测试")
class AgentReplayTest {

    private static final long TEST_USER_ID = 101L;

    private final ObjectMapper mapper = new ObjectMapper();

    private record GoldenCase(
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
            List<String> mustNotContain) {
    }

    @BeforeEach
    void authenticate() {
        CustomUserDetails principal = mock(CustomUserDetails.class);
        when(principal.getUserId()).thenReturn(TEST_USER_ID);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "", List.of()));
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("离线回放全部 Golden Fixtures：路由、证据审稿、代际隔离与 Turn 事件流 100% 吻合")
    void replayAllGoldenFixturesZeroToken() throws Exception {
        List<GoldenCase> cases;
        try (InputStream is = getClass().getClassLoader().getResourceAsStream("replay/chat-golden-cases.json")) {
            assertNotNull(is, "缺少 replay/chat-golden-cases.json");
            cases = mapper.readValue(is, new TypeReference<>() {});
        }
        assertFalse(cases.isEmpty(), "Golden Fixture 用例不能为空");

        for (GoldenCase tc : cases) {
            runOneFixture(tc);
        }
    }

    private void runOneFixture(GoldenCase tc) throws Exception {
        ChatBudget budget = mock(ChatBudget.class);
        ChatBudget.Turn turn = mock(ChatBudget.Turn.class);
        String turnId = "replay-turn-" + tc.id();
        when(budget.open(TEST_USER_ID)).thenReturn(turn);
        when(turn.id()).thenReturn(turnId);
        when(turn.recent(anyString())).thenReturn("");

        ChatPolicyModel policy = mock(ChatPolicyModel.class);
        if ("OUT_OF_SCOPE".equals(tc.scopeRoute())) {
            when(policy.decide(eq(null), anyString(), any(), eq(turn), eq(768), any()))
                    .thenReturn(Mono.just(mapper.createObjectNode().put("route", "OUT_OF_SCOPE")));
        }

        ChatScope scope = switch (tc.scopeRoute()) {
            case "DIRECT", "OUT_OF_SCOPE" -> new ChatScope(null, policy);
            default -> {
                ChatScope mockScope = mock(ChatScope.class);
                ChatScope.Route route = ChatScope.Route.valueOf(tc.scopeRoute());
                when(mockScope.classify(anyString(), anyString(), eq(tc.sessionId()), eq(turn)))
                        .thenAnswer(call -> Mono.just(new ChatScope.Decision(route, call.getArgument(0))));
                yield mockScope;
            }
        };

        HarnessAgent replayAgent = mock(HarnessAgent.class);
        when(replayAgent.call(anyList(), any(RuntimeContext.class)))
                .thenReturn(Mono.just(new AssistantMessage(tc.recordedDraft())));

        TaskContextService tasks = mock(TaskContextService.class);
        when(tasks.describeForPrompt(anyList(), any())).thenReturn("");
        when(tasks.resolveMapReferences(eq(null), any()))
                .thenReturn(new TaskContextService.MapReferences(List.of(), 0, 0));

        ChatTurnAttemptStore attemptStore = new ChatTurnAttemptStore();
        InMemoryTurnEventStore eventStore = new InMemoryTurnEventStore();

        AgentController controller = new AgentController(
                replayAgent, mock(ModelService.class), null, tasks, null,
                RagProperties.defaults(), mapper, budget, scope, policy,
                attemptStore, eventStore);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        byte[] reqBody = mapper.writeValueAsBytes(Map.of(
                "question", tc.question(),
                "sessionId", tc.sessionId()));

        MvcResult result = mvc.perform(post("/v0/bank/ai/agent/chat")
                        .contentType("application/json")
                        .content(reqBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(tc.expectedStatus()))
                .andReturn();

        String bodyStr = result.getResponse().getContentAsString();
        for (String forbidden : tc.mustNotContain()) {
            assertFalse(bodyStr.contains(forbidden),
                    "用例 [" + tc.id() + "] 响应不应包含敏感/被拦截文本: " + forbidden);
        }

        if (tc.expectAgentInvoked()) {
            verify(replayAgent, times(1)).call(anyList(), any(RuntimeContext.class));
        } else {
            verifyNoInteractions(replayAgent);
        }

        // 校验 P1 失败隔离代际是否按预期触发
        if (tc.expectQuarantined()) {
            assertEquals(1, attemptStore.currentEpoch(TEST_USER_ID, tc.sessionId()),
                    "用例 [" + tc.id() + "] 审稿驳回后应立即递增会话代际");
            assertEquals(tc.sessionId() + "#g1",
                    attemptStore.resolveRuntimeSessionId(TEST_USER_ID, tc.sessionId()));
            assertEquals(1, attemptStore.getAttemptsForUser(TEST_USER_ID).size());
        } else {
            assertEquals(0, attemptStore.currentEpoch(TEST_USER_ID, tc.sessionId()),
                    "用例 [" + tc.id() + "] 正常路径不应触发会话隔离");
        }

        // 校验 P2 Turn 级事实事件序列完整性与严格递增 seq
        List<TurnEvent> recorded = eventStore.findByTurn(turnId, TEST_USER_ID);
        List<String> actualTypes = recorded.stream().map(e -> e.eventType().name()).toList();
        assertEquals(tc.expectedEventSequence(), actualTypes,
                "用例 [" + tc.id() + "] Turn 事件序列不匹配");
        for (int i = 0; i < recorded.size(); i++) {
            assertEquals(i + 1, recorded.get(i).seq(), "事件 seq 必须从 1 严格递增");
        }

        // 校验 Turn 事件查询接口：本人可读，他人 fail-closed 返回空
        mvc.perform(get("/v0/bank/ai/agent/turns/" + turnId + "/events"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(tc.expectedEventSequence().size()));
        assertTrue(eventStore.findByTurn(turnId, 9999L).isEmpty(),
                "跨用户读取 Turn 事件必须返回空列表");
    }
}
