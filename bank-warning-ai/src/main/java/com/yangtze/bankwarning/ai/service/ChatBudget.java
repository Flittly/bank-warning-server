package com.yangtze.bankwarning.ai.service;

import com.yangtze.bankwarning.ai.config.RagProperties;
import io.agentscope.core.model.ChatUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/** Account-wide limits shared by both chat endpoints and all server instances. */
@Service
public class ChatBudget {
    private static final Logger log = LoggerFactory.getLogger(ChatBudget.class);
    private static final Duration CONTEXT_TTL = Duration.ofHours(12);
    private static final ZoneId QUOTA_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DefaultRedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
            local now = tonumber(redis.call('TIME')[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[2], '-inf', now)
            if tonumber(redis.call('GET', KEYS[1]) or '0') >= tonumber(ARGV[1]) then return 1 end
            if redis.call('INCR', KEYS[1]) == 1 then redis.call('EXPIRE', KEYS[1], 60) end
            if redis.call('ZCARD', KEYS[2]) >= tonumber(ARGV[2]) then return 2 end
            redis.call('ZADD', KEYS[2], now + tonumber(ARGV[4]), ARGV[3])
            redis.call('EXPIRE', KEYS[2], tonumber(ARGV[4]))
            return 0
            """, Long.class);
    private static final DefaultRedisScript<Long> RESERVE = new DefaultRedisScript<>("""
            local used = tonumber(redis.call('GET', KEYS[1]) or '0')
            if used + tonumber(ARGV[1]) > tonumber(ARGV[2]) then return 0 end
            redis.call('INCRBY', KEYS[1], ARGV[1])
            if used == 0 then redis.call('EXPIRE', KEYS[1], 172800) end
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> ADJUST = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
            return redis.call('INCRBY', KEYS[1], ARGV[1])
            """, Long.class);

    private final StringRedisTemplate redis;
    private final int requestsPerMinute;
    private final int concurrentTurns;
    private final long dailyTokens;
    private final long leaseSeconds;

    public ChatBudget(StringRedisTemplate redis, RagProperties settings,
                      @Value("${app.ai.chat.requests-per-minute:20}") int requestsPerMinute,
                      @Value("${app.ai.chat.concurrent-turns:2}") int concurrentTurns,
                      @Value("${app.ai.chat.daily-tokens:300000}") long dailyTokens) {
        this.redis = redis;
        this.requestsPerMinute = Math.max(1, requestsPerMinute);
        this.concurrentTurns = Math.max(1, concurrentTurns);
        this.dailyTokens = Math.max(1, dailyTokens);
        this.leaseSeconds = Duration.ofMillis(settings.sseTimeoutMs).toSeconds() + 60;
    }

    public Turn open(Long userId) {
        if (userId == null) throw new Rejected("login-required", "请先登录，再使用平台问答。");
        String prefix = "yzw:chat:{" + userId + "}:";
        String turnId = UUID.randomUUID().toString();
        final Long status;
        try {
            status = redis.execute(ACQUIRE, List.of(prefix + "requests", prefix + "active"),
                    Integer.toString(requestsPerMinute), Integer.toString(concurrentTurns),
                    turnId, Long.toString(leaseSeconds));
        } catch (RuntimeException error) {
            throw unavailable(error);
        }
        if (status == null) throw unavailable(null);
        if (status == 1) throw new Rejected("rate-limit", "提问过于频繁，请稍后再试。");
        if (status == 2) throw new Rejected("concurrency-limit", "当前账号有正在处理的问答，请等本轮结束后再试。");
        return new Turn(prefix, turnId);
    }

    public class Turn implements AutoCloseable {
        private final String prefix;
        private final String id;
        private final AtomicLong charged = new AtomicLong();
        private final AtomicBoolean closed = new AtomicBoolean();

        private Turn(String prefix, String id) {
            this.prefix = prefix;
            this.id = id;
        }

        public String id() { return id; }
        public long chargedTokens() { return charged.get(); }

        public Reservation reserve(long maximum) {
            String key = prefix + "tokens:" + LocalDate.now(QUOTA_ZONE);
            final Long allowed;
            try {
                allowed = redis.execute(RESERVE, List.of(key), Long.toString(maximum), Long.toString(dailyTokens));
            } catch (RuntimeException error) {
                throw unavailable(error);
            }
            if (allowed == null) throw unavailable(null);
            if (allowed != 1) throw new Rejected("token-budget", "本账号的问答用量已达预算，或本次所需预算超过剩余额度。");
            charged.addAndGet(maximum);
            return new Reservation(key, maximum, charged);
        }

        /** The scope model sees at most the last accepted task-related exchange, never a rejected question. */
        public String recent(String sessionId) {
            if (!usableSessionId(sessionId)) return "";
            try {
                String prior = redis.opsForValue().get(prefix + "context:" + sessionId);
                return prior == null ? "" : prior;
            } catch (RuntimeException error) {
                log.debug("[chat-budget] context read failed turnId={}", id);
                return "";
            }
        }

        public void remember(String sessionId, String acceptedQuestion, String publishedAnswer) {
            if (!usableSessionId(sessionId)) return;
            String exchange = "上轮用户问题：" + clip(acceptedQuestion, 400)
                    + "\n上轮已发布回答：" + clip(publishedAnswer, 600);
            try {
                redis.opsForValue().set(prefix + "context:" + sessionId, exchange, CONTEXT_TTL);
            } catch (RuntimeException error) {
                log.debug("[chat-budget] context write failed turnId={}", id);
            }
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try {
                redis.opsForZSet().remove(prefix + "active", id);
            } catch (RuntimeException error) {
                log.warn("[chat-budget] lease release failed turnId={}", id);
            }
        }
    }

    public class Reservation {
        private final String key;
        private final long reserved;
        private final AtomicLong charged;
        private final AtomicBoolean settled = new AtomicBoolean();

        private Reservation(String key, long reserved, AtomicLong charged) {
            this.key = key;
            this.reserved = reserved;
            this.charged = charged;
        }

        /** Leave the conservative reservation charged when the provider yields no usage or the call is cancelled. */
        public void settle(ChatUsage usage) {
            if (usage == null || usage.getTotalTokens() <= 0 || !settled.compareAndSet(false, true)) return;
            long delta = usage.getTotalTokens() - reserved;
            try {
                redis.execute(ADJUST, List.of(key), Long.toString(delta));
                charged.addAndGet(delta);
            } catch (RuntimeException error) {
                log.warn("[chat-budget] provider usage settlement failed");
            }
        }
    }

    public static class Rejected extends RuntimeException {
        private final String code;

        private Rejected(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() { return code; }
    }

    private static Rejected unavailable(RuntimeException error) {
        log.warn("[chat-budget] quota store unavailable: {}", error == null ? "empty response" : error.getClass().getSimpleName());
        return new Rejected("budget-unavailable", "问答用量服务暂时不可用，请稍后再试。");
    }

    static long estimate(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }

    static String clip(String value, int length) {
        if (value == null || value.length() <= length) return value == null ? "" : value;
        int end = Character.isHighSurrogate(value.charAt(length - 1)) ? length - 1 : length;
        return value.substring(0, end);
    }

    private static boolean usableSessionId(String sessionId) {
        return sessionId != null && sessionId.matches("[A-Za-z0-9_.:-]{1,128}");
    }
}
