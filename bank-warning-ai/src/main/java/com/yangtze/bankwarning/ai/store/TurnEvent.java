package com.yangtze.bankwarning.ai.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * Turn 级结构化事实事件（P2：Model-visible ⟺ Logged）。
 *
 * <p>每一轮问答从入口路由、Prompt 组装、工具调用到证据审稿与最终发布，
 * 均以严格递增的 {@code seq} 落盘一条事件，使任意一次线上问答可按 {@code turnId}
 * 完整还原，并可直接导出为离线回放测试的 Golden Fixture。
 */
public record TurnEvent(
        String turnId,
        String sessionId,
        Long userId,
        int seq,
        Type eventType,
        Map<String, Object> payload,
        LocalDateTime createdAt) {

    public enum Type {
        TURN_START,
        SCOPE_DECISION,
        PROMPT_ASSEMBLED,
        MODEL_CALL_END,
        RAG_RETRIEVED,
        TOOL_CALL,
        TOOL_SKIPPED,
        TOOL_RESULT,
        STAGE_CHANGE,
        STEER_RECEIVED,
        REPAIR_START,
        REPAIR_END,
        ASSISTANT_DRAFT,
        EVIDENCE_REVIEW,
        WORKFLOW_STEP,
        TURN_END
    }

    private static final Logger log = LoggerFactory.getLogger(TurnEvent.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public String payloadJson() {
        if (payload == null || payload.isEmpty()) {
            return "{}";
        }
        try {
            return MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            log.warn("[turn-event] payload 序列化失败，降级为空对象: {}", e.getMessage());
            return "{}";
        }
    }
}
