package com.yangtze.bankwarning.ai.middleware;

import com.yangtze.bankwarning.ai.context.AiCaller;
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.ai.store.TurnEventStore;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import reactor.core.publisher.Flux;

import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * 按用户隔离且有界的推理追踪中间件。
 *
 * <p>早先使用全局共享的 {@code CopyOnWriteArrayList}，导致两类严重问题：
 * <ol>
 *   <li>多用户并发或错峰调用 {@code /thoughts} 时互相看到工具结果、互相清空；</li>
 *   <li>长期无人清空时列表无限增长，导致内存泄漏。</li>
 * </ol>
 *
 * <p>现改为按 {@code userId} 分区存储并施加单用户条数、单条长度与总分区数上限；
 * 无法从 {@link RuntimeContext} 解析出有效 {@code userId} 时按 fail-closed 跳过写入，
 * 绝不落入任何共享桶。
 */
public class ReasoningTraceMiddleware implements MiddlewareBase {

    static final int MAX_ENTRIES_PER_USER = 200;
    static final int MAX_USER_BUCKETS = 256;
    static final int MAX_CONTENT_CHARS = 4000;

    private final ConcurrentHashMap<Long, Deque<ThoughtLogEntry>> logsByUser = new ConcurrentHashMap<>();

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        Long ownerUserId = resolveOwnerUserId(ctx);
        if (ownerUserId == null) {
            return next.apply(input);
        }

        String agentName = agent != null ? agent.getName() : "unknown";
        String sessionId = ctx != null ? ctx.getSessionId() : null;
        TurnEventStore.TurnEventCollector turnCollector =
                ctx != null ? ctx.get(TurnEventStore.TurnEventCollector.class) : null;

        for (ToolUseBlock toolUse : input.toolCalls()) {
            String actionText = truncate(toolUse.getName() + "(" + toolUse.getInput() + ")");
            append(ownerUserId, new ThoughtLogEntry(
                    LocalDateTime.now(), agentName, "action",
                    actionText,
                    sessionId));
            if (turnCollector != null) {
                turnCollector.emit(TurnEvent.Type.TOOL_CALL, Map.of(
                        "agent", agentName,
                        "toolCallId", toolUse.getId() == null ? "" : toolUse.getId(),
                        "tool", toolUse.getName() == null ? "" : toolUse.getName(),
                        "input", truncate(String.valueOf(toolUse.getInput()))));
            }
        }

        Map<String, StringBuilder> resultBuffers = new ConcurrentHashMap<>();

        return next.apply(input)
                .doOnNext(event -> {
                    if (event instanceof ToolResultTextDeltaEvent delta) {
                        resultBuffers.computeIfAbsent(delta.getToolCallId(), k -> new StringBuilder())
                                .append(delta.getDelta());
                    } else if (event instanceof ToolResultEndEvent end) {
                        StringBuilder buf = resultBuffers.remove(end.getToolCallId());
                        String result = buf != null ? buf.toString() : "";
                        String truncated = truncate(result);
                        append(ownerUserId, new ThoughtLogEntry(
                                LocalDateTime.now(), agentName, "result",
                                truncated,
                                sessionId));
                        if (turnCollector != null) {
                            turnCollector.emit(TurnEvent.Type.TOOL_RESULT, Map.of(
                                    "agent", agentName,
                                    "toolCallId", end.getToolCallId() == null ? "" : end.getToolCallId(),
                                    "tool", end.getToolCallName() == null ? "" : end.getToolCallName(),
                                    "result", truncated));
                        }
                    }
                });
    }

    /**
     * 仅返回指定用户自己的推理日志；{@code userId} 为 null 时 fail-closed 返回空列表。
     */
    public List<ThoughtLogEntry> getLogForUser(Long userId) {
        if (userId == null) {
            return List.of();
        }
        Deque<ThoughtLogEntry> deque = logsByUser.get(userId);
        if (deque == null) {
            return List.of();
        }
        synchronized (deque) {
            return Collections.unmodifiableList(new ArrayList<>(deque));
        }
    }

    /**
     * 仅清空指定用户自己的推理日志；{@code userId} 为 null 时什么都不做。
     */
    public void clearLogForUser(Long userId) {
        if (userId == null) {
            return;
        }
        logsByUser.remove(userId);
    }

    private void append(Long userId, ThoughtLogEntry entry) {
        if (logsByUser.size() >= MAX_USER_BUCKETS && !logsByUser.containsKey(userId)) {
            evictOldestBucket();
        }
        Deque<ThoughtLogEntry> deque = logsByUser.computeIfAbsent(userId, k -> new ArrayDeque<>());
        synchronized (deque) {
            while (deque.size() >= MAX_ENTRIES_PER_USER) {
                deque.pollFirst();
            }
            deque.addLast(entry);
        }
    }

    private void evictOldestBucket() {
        Long oldestKey = null;
        LocalDateTime oldestTime = null;
        for (Map.Entry<Long, Deque<ThoughtLogEntry>> e : logsByUser.entrySet()) {
            Deque<ThoughtLogEntry> d = e.getValue();
            LocalDateTime last;
            synchronized (d) {
                ThoughtLogEntry tail = d.peekLast();
                last = tail != null ? tail.getTimestamp() : LocalDateTime.MIN;
            }
            if (oldestTime == null || last.isBefore(oldestTime)) {
                oldestTime = last;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) {
            logsByUser.remove(oldestKey);
        }
    }

    private static Long resolveOwnerUserId(RuntimeContext ctx) {
        if (ctx == null) {
            return null;
        }
        AiCaller caller = ctx.get(AiCaller.class);
        if (caller != null) {
            return caller.isAuthenticated() ? caller.userId() : null;
        }
        String rawUserId = ctx.getUserId();
        if (rawUserId == null || rawUserId.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(rawUserId.strip());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String truncate(String text) {
        if (text == null || text.length() <= MAX_CONTENT_CHARS) {
            return text == null ? "" : text;
        }
        return text.substring(0, MAX_CONTENT_CHARS) + "...[truncated]";
    }

    public static class ThoughtLogEntry {
        private LocalDateTime timestamp;
        private String agentName;
        private String type;
        private String content;
        private String sessionId;

        public ThoughtLogEntry() {
        }

        public ThoughtLogEntry(LocalDateTime timestamp, String agentName, String type, String content) {
            this(timestamp, agentName, type, content, null);
        }

        public ThoughtLogEntry(LocalDateTime timestamp, String agentName, String type, String content, String sessionId) {
            this.timestamp = timestamp;
            this.agentName = agentName;
            this.type = type;
            this.content = content;
            this.sessionId = sessionId;
        }

        public LocalDateTime getTimestamp() {
            return timestamp;
        }

        public void setTimestamp(LocalDateTime timestamp) {
            this.timestamp = timestamp;
        }

        public String getAgentName() {
            return agentName;
        }

        public void setAgentName(String agentName) {
            this.agentName = agentName;
        }

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content;
        }

        public String getSessionId() {
            return sessionId;
        }

        public void setSessionId(String sessionId) {
            this.sessionId = sessionId;
        }
    }
}
