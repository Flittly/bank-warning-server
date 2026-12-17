package com.yangtze.bankwarning.ai.service;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * 三层结构化错误分类与瞬时重试工具（DSH {@code HarnessError} 分层思想）。
 *
 * <ul>
 *   <li>{@link Category#TRANSIENT}：网络抖动、下游限流、临时超时 —— 允许有界退避重试，绝不扣减 {@link ChatEvidence} 业务配额；</li>
 *   <li>{@link Category#RECOVERABLE_POLICY}：审稿发现引用错漏或口径缺口 —— 触发最多 1 次有界自修复（{@code REPAIR_STEP}）；</li>
 *   <li>{@link Category#FATAL}：未认证、预算耗尽、沙箱拦截、参数非法 —— 立刻 Fail-Closed 终止。</li>
 * </ul>
 */
public final class HarnessErrorCategory {

    private HarnessErrorCategory() {
    }

    public enum Category {
        TRANSIENT,
        RECOVERABLE_POLICY,
        FATAL
    }

    public static Category classify(Throwable error) {
        if (error == null) {
            return Category.FATAL;
        }
        if (error instanceof ChatBudget.Rejected) {
            return Category.FATAL;
        }
        if (error instanceof SecurityException || error instanceof IllegalArgumentException) {
            return Category.FATAL;
        }
        Throwable cursor = error;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof TimeoutException
                    || cursor instanceof SocketTimeoutException
                    || cursor instanceof IOException
                    || cursor instanceof org.springframework.dao.TransientDataAccessException
                    || cursor instanceof org.springframework.web.client.ResourceAccessException) {
                return Category.TRANSIENT;
            }
            String msg = cursor.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("429") || lower.contains("rate limit")
                        || lower.contains("timeout") || lower.contains("connection reset")
                        || lower.contains("temporarily unavailable")) {
                    return Category.TRANSIENT;
                }
            }
            cursor = cursor.getCause();
        }
        return Category.FATAL;
    }

    public static boolean isTransient(Throwable error) {
        return classify(error) == Category.TRANSIENT;
    }

    /** 对幂等只读操作执行有界瞬时重试（默认最多 2 次尝试）。 */
    public static <T> T retryTransient(Supplier<T> action, int maxAttempts, long initialBackoffMs) {
        int attempts = Math.max(1, maxAttempts);
        long delay = Math.max(0L, initialBackoffMs);
        RuntimeException last = null;
        for (int i = 1; i <= attempts; i++) {
            try {
                return action.get();
            } catch (RuntimeException e) {
                last = e;
                if (i >= attempts || !isTransient(e)) {
                    throw e;
                }
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                    delay = Math.min(delay * 2, 2000L);
                }
            }
        }
        throw last;
    }
}
