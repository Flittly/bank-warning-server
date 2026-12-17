package com.yangtze.bankwarning.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatScopeTest {
    private final ChatPolicyModel policy = mock(ChatPolicyModel.class);
    private final Model classifier = mock(Model.class);
    private final ChatBudget.Turn turn = mock(ChatBudget.Turn.class);
    private final ChatScope scope = new ChatScope(classifier, policy);
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void onlyStandaloneGreetingsOrCapabilityQuestionsUseFixedReplies() {
        assertNotNull(scope.directReply("你好！"));
        assertNotNull(scope.directReply("你好呀！"));
        assertNotNull(scope.directReply("你可以干什么？"));
        assertNotNull(scope.directReply("你好，请问你是谁？"));
        assertNotNull(scope.directReply("你好呀，请问你是谁呢？"));
        assertNotNull(scope.directReply("谢谢啦~"));
        assertNotNull(scope.directReply("您好，你能帮我做什么？"));
        assertNull(scope.directReply("你好呀，请查这条断面的风险等级"));
        assertNull(scope.directReply("你好，请查这条断面的风险等级"));
        verifyNoInteractions(policy);
    }

    @Test
    void adjacentGeologyAndMixedQuestionsAreAllowedWithoutAddingUnrelatedText() {
        when(turn.recent("s1")).thenReturn("");
        when(policy.decide(eq(classifier), contains("地理、地质"), anyMap(), eq(turn), eq(768), eq(Duration.ofSeconds(12))))
                .thenReturn(Mono.just(mapper.createObjectNode().put("route", "GENERAL")),
                        Mono.just(mapper.createObjectNode().put("route", "MIXED_GENERAL")
                                .put("relatedQuestion", "冲积平原是怎么形成的？")));
        var related = scope.classify("砂层和黏土层的区别", "", "s1", turn).block();
        assertTrue(related.allowed() && related.general());
        var mixed = scope.classify("先赏析《黄鹤楼》，再说冲积平原是怎么形成的？", "", "s1", turn).block();
        assertEquals("冲积平原是怎么形成的？", mixed.question());
    }

    @Test
    void malformedClassificationRemainsUnavailableInsteadOfAdmittingTheQuestion() {
        when(turn.recent("s1")).thenReturn("上轮讨论过冲刷");
        when(policy.decide(eq(classifier), anyString(), eq(Map.of("question", "那这个呢？",
                "verifiedSelection", "已选断面", "recentAcceptedExchange", "上轮讨论过冲刷")),
                eq(turn), anyInt(), any()))
                .thenReturn(Mono.just(mapper.createObjectNode().put("route", "UNKNOWN")));
        var result = scope.classify("那这个呢？", "已选断面", "s1", turn).block();
        assertEquals(ChatScope.Route.UNAVAILABLE, result.route());
        assertFalse(result.allowed());
    }
}
