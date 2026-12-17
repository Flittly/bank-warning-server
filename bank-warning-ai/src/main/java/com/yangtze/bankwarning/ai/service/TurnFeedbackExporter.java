package com.yangtze.bankwarning.ai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangtze.bankwarning.ai.store.TurnEvent;
import com.yangtze.bankwarning.ai.store.TurnEventStore;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 线上轨迹脱敏导出器（Pi JSONL 轨迹格式 + DSH 无 Key 回放 Fixture 桥梁）。
 *
 * <p>将指定 {@code turnId}（或线上点踩 / 审稿驳回 / RAG 空召回的对话轮次）的完整 {@link TurnEvent}
 * 序列脱敏导出为每行一个 JSON 对象的 JSONL 文本，可直接沉淀为离线回放与 {@code AgentEvalCli} 用例。
 */
@Service
public class TurnFeedbackExporter {

    private static final Pattern API_KEY_PATTERN = Pattern.compile("(?:sk-[A-Za-z0-9_-]{8,}|Bearer\\s+[A-Za-z0-9._-]{12,})");

    private final TurnEventStore turnEventStore;
    private final ObjectMapper objectMapper;

    public TurnFeedbackExporter(TurnEventStore turnEventStore, ObjectMapper objectMapper) {
        this.turnEventStore = turnEventStore;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /** 导出单轮完整脱敏 JSONL 轨迹（严格按 {@code ownerUserId} fail-closed 隔离）。 */
    public String exportTurnAsJsonl(String turnId, Long ownerUserId) {
        if (turnEventStore == null || turnId == null || turnId.isBlank() || ownerUserId == null) {
            return "";
        }
        List<TurnEvent> events = turnEventStore.findByTurn(turnId.strip(), ownerUserId);
        return formatEventsAsJsonl(events);
    }

    /** 导出整个会话最近事件的脱敏 JSONL 轨迹。 */
    public String exportSessionAsJsonl(String sessionId, Long ownerUserId, int limit) {
        if (turnEventStore == null || sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return "";
        }
        List<TurnEvent> events = turnEventStore.findBySession(sessionId.strip(), ownerUserId, limit);
        return formatEventsAsJsonl(events);
    }

    String formatEventsAsJsonl(List<TurnEvent> events) {
        if (events == null || events.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (TurnEvent event : events) {
            Map<String, Object> record = new LinkedHashMap<>();
            record.put("turnId", event.turnId());
            record.put("sessionId", event.sessionId() == null ? "" : event.sessionId());
            record.put("seq", event.seq());
            record.put("type", event.eventType().name());
            record.put("payload", redactObject(event.payload()));
            if (event.createdAt() != null) {
                record.put("createdAt", event.createdAt().toString());
            }
            try {
                sb.append(objectMapper.writeValueAsString(record)).append('\n');
            } catch (Exception ignored) {
                // 单行序列化失败不影响其余事件导出
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private Object redactObject(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof String str) {
            return API_KEY_PATTERN.matcher(str).replaceAll("[REDACTED]");
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                String lower = key.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("apikey") || lower.contains("api_key")
                        || lower.contains("password") || lower.contains("secret") || lower.contains("token")) {
                    // 保留 token 计数类数字指标（如 totalTokens / inputTokens），仅脱敏字符串密钥
                    if (e.getValue() instanceof Number) {
                        copy.put(key, e.getValue());
                    } else {
                        copy.put(key, "[REDACTED]");
                    }
                } else {
                    copy.put(key, redactObject(e.getValue()));
                }
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(this::redactObject).toList();
        }
        return value;
    }
}
