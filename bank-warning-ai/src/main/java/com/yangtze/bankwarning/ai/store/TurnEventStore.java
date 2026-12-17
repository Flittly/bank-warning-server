package com.yangtze.bankwarning.ai.store;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Turn 级事实事件存储契约。
 *
 * <p>所有写入遵循「绝不拖垮主链路」原则（异常内部降级）；
 * 所有读取强制按 {@code ownerUserId} 隔离（fail-closed）。
 */
public interface TurnEventStore {

    /** 追加一条事件；失败时只打日志、绝不抛异常中断对话。 */
    void append(TurnEvent event);

    /**
     * 按 {@code turnId} 与 {@code ownerUserId} 查询整轮事件流（按 {@code seq} 升序）。
     * {@code ownerUserId} 为 null 时 fail-closed 返回空列表。
     */
    List<TurnEvent> findByTurn(String turnId, Long ownerUserId);

    /**
     * 按 {@code sessionId} 与 {@code ownerUserId} 查询会话级最近事件（供离线导出与排障）。
     * 默认返回空列表，具体存储可覆写。
     */
    default List<TurnEvent> findBySession(String sessionId, Long ownerUserId, int limit) {
        return List.of();
    }

    /** 为单轮问答创建一个线程安全的顺序收集器（通过 RuntimeContext 透传给工具与中间件）。 */
    default TurnEventCollector newCollector(String turnId, String sessionId, Long userId) {
        return new TurnEventCollector(this, turnId, sessionId, userId);
    }

    /** 单轮问答的顺序事件发射器（维护单轮内严格递增的 seq）。 */
    final class TurnEventCollector {
        private final TurnEventStore store;
        private final String turnId;
        private final String sessionId;
        private final Long userId;
        private final AtomicInteger seq = new AtomicInteger(0);

        public TurnEventCollector(TurnEventStore store, String turnId, String sessionId, Long userId) {
            this.store = store;
            this.turnId = turnId;
            this.sessionId = sessionId;
            this.userId = userId;
        }

        public String turnId() {
            return turnId;
        }

        public String sessionId() {
            return sessionId;
        }

        public Long userId() {
            return userId;
        }

        public void emit(TurnEvent.Type type, Map<String, Object> payload) {
            if (store == null || turnId == null || turnId.isBlank() || type == null) {
                return;
            }
            store.append(new TurnEvent(
                    turnId,
                    sessionId,
                    userId,
                    seq.incrementAndGet(),
                    type,
                    payload == null ? Map.of() : payload,
                    LocalDateTime.now()));
        }
    }
}
