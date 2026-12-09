package com.yangtze.bankwarning.ai.service;

import com.yangtze.bankwarning.ai.config.RagProperties;
import io.agentscope.core.model.ChatUsage;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatBudgetTest {
    @Test
    @SuppressWarnings("unchecked")
    void accountAdmissionAndModelReservationsShareTheSameQuotaAndReleaseOnce() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ZSetOperations<String, String> leases = mock(ZSetOperations.class);
        when(redis.opsForZSet()).thenReturn(leases);
        when(redis.execute(any(RedisScript.class), eq(List.of("yzw:chat:{9}:requests", "yzw:chat:{9}:active")),
                eq("20"), eq("2"), anyString(), anyString())).thenReturn(0L);
        when(redis.execute(any(RedisScript.class), argThat(keys -> keys.getFirst().startsWith("yzw:chat:{9}:tokens:")),
                eq("2000"), eq("300000"))).thenReturn(1L, 0L);
        ChatBudget budget = new ChatBudget(redis, RagProperties.defaults(), 20, 2, 300000);
        try (var turn = budget.open(9L)) {
            var reservation = turn.reserve(2000);
            reservation.settle(ChatUsage.builder().inputTokens(100).outputTokens(20).build());
            assertEquals(120, turn.chargedTokens());
            var denied = assertThrows(ChatBudget.Rejected.class, () -> turn.reserve(2000));
            assertEquals("token-budget", denied.code());
            turn.close();
            verify(leases).remove(eq("yzw:chat:{9}:active"), eq(turn.id()));
        }
        verifyNoMoreInteractions(leases);
    }
}
