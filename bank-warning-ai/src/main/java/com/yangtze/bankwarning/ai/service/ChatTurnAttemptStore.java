package com.yangtze.bankwarning.ai.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 失败隔离与会话防污染守卫（P1）。
 *
 * <p>承担两项职责：
 * <ol>
 *   <li><b>Attempt 审计留痕（按 {@code userId} 隔离、有界）</b>：
 *       当某轮问答发生超时、客户端断连、模型/工具异常或被 {@link ChatEvidence} 审稿驳回时，
 *       记入本审计表供排查，绝不混入正式对话记忆；</li>
 *   <li><b>脏会话代际隔离（Session Epoch Quarantine）</b>：
 *       一旦某 {@code (userId, sessionId)} 发生非正常终态（超时/断连/异常/审稿驳回），
 *       底层 {@code HarnessAgent} 的会话记忆里可能残留未闭合的 {@code ToolUseBlock} 或被拦截的幻觉草稿。
 *       本组件立即递增该会话的执行代际（epoch），使下一轮在干净的新代际下运行，
 *       彻底杜绝 LLM API 400 协议错与单会话内部幻觉延续。</li>
 * </ol>
 */
@Service
public class ChatTurnAttemptStore {

    private static final Logger log = LoggerFactory.getLogger(ChatTurnAttemptStore.class);

    static final int MAX_ATTEMPTS_PER_USER = 100;
    static final int MAX_USER_BUCKETS = 256;
    static final int MAX_EPOCH_KEYS = 2048;

    private final ConcurrentHashMap<Long, Deque<AttemptRecord>> attemptsByUser = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, EpochEntry> sessionEpochs = new ConcurrentHashMap<>();

    /**
     * 计算传给 {@code HarnessAgent} 的运行时 {@code sessionId}。
     * 正常会话（epoch == 0）原样返回；被隔离过的会话自动附加 {@code #g<epoch>} 后缀。
     */
    public String resolveRuntimeSessionId(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return sessionId;
        }
        EpochEntry entry = sessionEpochs.get(epochKey(userId, sessionId));
        int epoch = entry == null ? 0 : entry.touchAndGet();
        return epoch <= 0 ? sessionId : sessionId + "#g" + epoch;
    }

    /** 查询当前会话是否曾因上一轮失败/驳回被隔离（epoch > 0）。 */
    public int currentEpoch(Long userId, String sessionId) {
        if (userId == null || sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        EpochEntry entry = sessionEpochs.get(epochKey(userId, sessionId));
        return entry == null ? 0 : entry.epoch();
    }

    /**
     * 记录一次失败/中断/审稿驳回尝试，并立即隔离该 {@code (userId, sessionId)} 的底层记忆代际。
     */
    public void recordAndQuarantine(Long userId, String sessionId, String turnId,
                                    String route, String status, String reason, long elapsedMs) {
        if (userId == null) {
            return;
        }
        int nextEpoch = quarantineSession(userId, sessionId);
        AttemptRecord record = new AttemptRecord(
                turnId,
                sessionId,
                userId,
                route == null ? "NONE" : route,
                status == null ? "failed" : status,
                reason == null ? "" : reason,
                Math.max(0L, elapsedMs),
                nextEpoch,
                LocalDateTime.now());
        appendAttempt(userId, record);
        log.info("[chat-attempt] quarantined sessionId={}, userId={}, turnId={}, status={}, nextEpoch={}",
                sessionId, userId, turnId, status, nextEpoch);
    }

    /** 仅返回指定用户自己的失败/驳回审计记录；{@code userId == null} 时 fail-closed 返回空列表。 */
    public List<AttemptRecord> getAttemptsForUser(Long userId) {
        if (userId == null) {
            return List.of();
        }
        Deque<AttemptRecord> deque = attemptsByUser.get(userId);
        if (deque == null) {
            return List.of();
        }
        synchronized (deque) {
            return Collections.unmodifiableList(new ArrayList<>(deque));
        }
    }

    private int quarantineSession(Long userId, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        String key = epochKey(userId, sessionId);
        if (sessionEpochs.size() >= MAX_EPOCH_KEYS && !sessionEpochs.containsKey(key)) {
            evictOldestEpochs(Math.max(1, MAX_EPOCH_KEYS / 4));
        }
        return sessionEpochs.computeIfAbsent(key, k -> new EpochEntry()).incrementAndTouch();
    }

    /** 仅淘汰最久未活跃的 epoch 槽位，避免整表 clear() 清空正在活跃的在线用户隔离态。 */
    private void evictOldestEpochs(int count) {
        sessionEpochs.entrySet().stream()
                .sorted(java.util.Comparator.comparingLong(e -> e.getValue().lastTouchedMs()))
                .limit(count)
                .map(Map.Entry::getKey)
                .toList()
                .forEach(sessionEpochs::remove);
    }

    private static final class EpochEntry {
        private final AtomicInteger counter = new AtomicInteger(0);
        private volatile long lastTouchedMs = System.currentTimeMillis();

        int epoch() {
            return counter.get();
        }

        int touchAndGet() {
            lastTouchedMs = System.currentTimeMillis();
            return counter.get();
        }

        int incrementAndTouch() {
            lastTouchedMs = System.currentTimeMillis();
            return counter.incrementAndGet();
        }

        long lastTouchedMs() {
            return lastTouchedMs;
        }
    }

    private void appendAttempt(Long userId, AttemptRecord record) {
        if (attemptsByUser.size() >= MAX_USER_BUCKETS && !attemptsByUser.containsKey(userId)) {
            evictOldestUser();
        }
        Deque<AttemptRecord> deque = attemptsByUser.computeIfAbsent(userId, k -> new ArrayDeque<>());
        synchronized (deque) {
            while (deque.size() >= MAX_ATTEMPTS_PER_USER) {
                deque.pollFirst();
            }
            deque.addLast(record);
        }
    }

    private void evictOldestUser() {
        Long oldestKey = null;
        LocalDateTime oldestTime = null;
        for (Map.Entry<Long, Deque<AttemptRecord>> e : attemptsByUser.entrySet()) {
            Deque<AttemptRecord> d = e.getValue();
            LocalDateTime last;
            synchronized (d) {
                AttemptRecord tail = d.peekLast();
                last = tail != null ? tail.createdAt() : LocalDateTime.MIN;
            }
            if (oldestTime == null || last.isBefore(oldestTime)) {
                oldestTime = last;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) {
            attemptsByUser.remove(oldestKey);
        }
    }

    private static String epochKey(Long userId, String sessionId) {
        return userId + ":" + sessionId.strip();
    }

    public record AttemptRecord(
            String turnId,
            String sessionId,
            Long userId,
            String route,
            String status,
            String reason,
            long elapsedMs,
            int nextEpoch,
            LocalDateTime createdAt) {
    }
}
