package com.yangtze.bankwarning.ai.store;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yangtze.bankwarning.ai.config.RagProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 基于 PostgreSQL / JDBC 的 Turn 级事实事件存储（照 {@link JdbcRagTraceStore} 范式自举建表）。
 *
 * <p>写事件绝不影响问答主链路：开关关闭时直接跳过，数据库异常仅打 warn。
 */
@Component
public class JdbcTurnEventStore implements TurnEventStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcTurnEventStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    private static final String INSERT_SQL = """
            INSERT INTO ai_agent_turn_events
                (turn_id, session_id, user_id, seq, event_type, payload_json, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_BY_TURN_SQL = """
            SELECT turn_id, session_id, user_id, seq, event_type, payload_json, created_at
              FROM ai_agent_turn_events
             WHERE turn_id = ?
               AND user_id = ?
             ORDER BY seq ASC
            """;

    private static final String SELECT_BY_SESSION_SQL = """
            SELECT turn_id, session_id, user_id, seq, event_type, payload_json, created_at
              FROM ai_agent_turn_events
             WHERE session_id = ?
               AND user_id = ?
             ORDER BY id ASC
             LIMIT ?
            """;

    private final JdbcTemplate jdbcTemplate;
    private final RagProperties props;

    public JdbcTurnEventStore(JdbcTemplate jdbcTemplate, RagProperties props) {
        this.jdbcTemplate = jdbcTemplate;
        this.props = props;
    }

    @PostConstruct
    public void init() {
        try {
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS ai_agent_turn_events (
                        id           BIGSERIAL PRIMARY KEY,
                        turn_id      VARCHAR(128) NOT NULL,
                        session_id   VARCHAR(128),
                        user_id      BIGINT,
                        seq          INT          NOT NULL,
                        event_type   VARCHAR(32)  NOT NULL,
                        payload_json TEXT         NOT NULL,
                        created_at   TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )""");
            jdbcTemplate.execute(
                    "CREATE INDEX IF NOT EXISTS idx_ai_turn_events_turn_seq ON ai_agent_turn_events(turn_id, seq)");
            jdbcTemplate.execute(
                    "CREATE INDEX IF NOT EXISTS idx_ai_turn_events_user_time ON ai_agent_turn_events(user_id, created_at)");
            log.info("[turn-event] ai_agent_turn_events 表已就绪");
        } catch (Exception e) {
            log.warn("[turn-event] ai_agent_turn_events 自举建表失败（Turn 留痕将不可用）: {}", e.getMessage());
        }
    }

    @Override
    public void append(TurnEvent event) {
        if (!props.traceEnabled || event == null) {
            return;
        }
        try {
            jdbcTemplate.update(INSERT_SQL,
                    event.turnId(),
                    event.sessionId(),
                    event.userId(),
                    event.seq(),
                    event.eventType().name(),
                    event.payloadJson(),
                    Timestamp.valueOf(event.createdAt() != null ? event.createdAt() : LocalDateTime.now()));
        } catch (Exception e) {
            log.warn("[turn-event] 写入事件失败（已忽略，不影响主链路）turnId={} type={}: {}",
                    event.turnId(), event.eventType(), e.getMessage());
        }
    }

    @Override
    public List<TurnEvent> findByTurn(String turnId, Long ownerUserId) {
        if (turnId == null || turnId.isBlank() || ownerUserId == null) {
            return List.of();
        }
        try {
            return jdbcTemplate.query(SELECT_BY_TURN_SQL, (rs, rowNum) -> mapRow(rs), turnId.strip(), ownerUserId);
        } catch (Exception e) {
            log.warn("[turn-event] 查询事件失败 turnId={}: {}", turnId, e.getMessage());
            return List.of();
        }
    }

    @Override
    public List<TurnEvent> findBySession(String sessionId, Long ownerUserId, int limit) {
        if (sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 500));
        try {
            return jdbcTemplate.query(SELECT_BY_SESSION_SQL, (rs, rowNum) -> mapRow(rs),
                    sessionId.strip(), ownerUserId, safeLimit);
        } catch (Exception e) {
            log.warn("[turn-event] 查询会话事件失败 sessionId={}: {}", sessionId, e.getMessage());
            return List.of();
        }
    }

    private static TurnEvent mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        String rawType = rs.getString("event_type");
        TurnEvent.Type type = parseType(rawType);
        Map<String, Object> payload = parsePayload(rs.getString("payload_json"));
        Timestamp ts = rs.getTimestamp("created_at");
        return new TurnEvent(
                rs.getString("turn_id"),
                rs.getString("session_id"),
                rs.getObject("user_id", Long.class),
                rs.getInt("seq"),
                type,
                payload,
                ts != null ? ts.toLocalDateTime() : LocalDateTime.MIN);
    }

    private static TurnEvent.Type parseType(String raw) {
        try {
            return TurnEvent.Type.valueOf(raw);
        } catch (Exception e) {
            return TurnEvent.Type.TURN_END;
        }
    }

    private static Map<String, Object> parsePayload(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(json, MAP_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
