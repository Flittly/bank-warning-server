package com.yangtze.bankwarning.ai.store;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 基于 PostgreSQL / JDBC 的树状单一会话真相源存储（自举建表，绝不阻塞应用启动）。
 *
 * <p>表设计遵循 06 号融合架构宪章：
 * <ul>
 *   <li>{@code ai_chat_session_nodes}：不可变树节点表（{@code parent_node_id} 构树、区分 {@code COMMITTED / QUARANTINED}）；</li>
 *   <li>{@code ai_chat_session_heads}：每个 {@code (user_id, session_id)} 的当前活动头指针，实现 O(1) 零拷贝 Fork。</li>
 * </ul>
 */
@Component
public class JdbcChatSessionNodeStore implements ChatSessionNodeStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcChatSessionNodeStore.class);

    private final JdbcTemplate jdbcTemplate;

    public JdbcChatSessionNodeStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void init() {
        try {
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS ai_chat_session_nodes (
                        node_id         VARCHAR(64)  PRIMARY KEY,
                        session_id      VARCHAR(128) NOT NULL,
                        parent_node_id  VARCHAR(64),
                        user_id         BIGINT       NOT NULL,
                        turn_id         VARCHAR(128),
                        node_type       VARCHAR(24)  NOT NULL,
                        visibility      VARCHAR(16)  NOT NULL,
                        display_json    TEXT         NOT NULL,
                        llm_text        TEXT,
                        token_estimate  INT          NOT NULL DEFAULT 0,
                        duration_ms     INT,
                        feedback        VARCHAR(16),
                        created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
                    )""");
            jdbcTemplate.execute(
                    "CREATE INDEX IF NOT EXISTS idx_chat_nodes_session_parent ON ai_chat_session_nodes(session_id, parent_node_id)");
            jdbcTemplate.execute(
                    "CREATE INDEX IF NOT EXISTS idx_chat_nodes_user_turn ON ai_chat_session_nodes(user_id, turn_id)");
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS ai_chat_session_heads (
                        user_id         BIGINT       NOT NULL,
                        session_id      VARCHAR(128) NOT NULL,
                        head_node_id    VARCHAR(64)  NOT NULL,
                        updated_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
                        PRIMARY KEY (user_id, session_id)
                    )""");
            log.info("[session-tree] ai_chat_session_nodes / ai_chat_session_heads 表已就绪");
        } catch (Exception e) {
            log.warn("[session-tree] 树状会话表自举建表失败（降级为仅记录日志）: {}", e.getMessage());
        }
    }

    @Override
    public void append(SessionNode node) {
        if (node == null || node.nodeId() == null || node.sessionId() == null || node.userId() == null) {
            return;
        }
        try {
            jdbcTemplate.update("""
                    INSERT INTO ai_chat_session_nodes
                        (node_id, session_id, parent_node_id, user_id, turn_id, node_type, visibility,
                         display_json, llm_text, token_estimate, duration_ms, feedback, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    node.nodeId(),
                    node.sessionId(),
                    node.parentNodeId(),
                    node.userId(),
                    node.turnId(),
                    node.nodeType().name(),
                    node.visibility().name(),
                    node.displayJson() == null ? "{}" : node.displayJson(),
                    node.llmText(),
                    Math.max(0, node.tokenEstimate()),
                    node.durationMs(),
                    node.feedback(),
                    Timestamp.valueOf(node.createdAt() != null ? node.createdAt() : LocalDateTime.now()));
            if (node.visibility() == Visibility.COMMITTED) {
                upsertHead(node.userId(), node.sessionId(), node.nodeId());
            }
        } catch (Exception e) {
            log.warn("[session-tree] 写入节点失败 nodeId={} sessionId={}: {}",
                    node.nodeId(), node.sessionId(), e.getMessage());
        }
    }

    @Override
    public Optional<String> findHeadNodeId(String sessionId, Long ownerUserId) {
        if (sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return Optional.empty();
        }
        try {
            List<String> rows = jdbcTemplate.query(
                    "SELECT head_node_id FROM ai_chat_session_heads WHERE user_id = ? AND session_id = ? LIMIT 1",
                    (rs, n) -> rs.getString("head_node_id"),
                    ownerUserId, sessionId.strip());
            return rows.isEmpty() ? Optional.empty() : Optional.ofNullable(rows.get(0));
        } catch (Exception e) {
            log.warn("[session-tree] 查询头节点失败 sessionId={}: {}", sessionId, e.getMessage());
            return Optional.empty();
        }
    }

    @Override
    public List<SessionNode> findBranchPath(String sessionId, Long ownerUserId) {
        Optional<String> head = findHeadNodeId(sessionId, ownerUserId);
        if (head.isEmpty()) {
            return List.of();
        }
        try {
            // 使用 PostgreSQL 递归 CTE 一次往返沿 parent_node_id 回溯到根（跨 Fork 祖先透明继承）
            List<SessionNode> reversed = jdbcTemplate.query("""
                    WITH RECURSIVE branch AS (
                        SELECT node_id, session_id, parent_node_id, user_id, turn_id, node_type, visibility,
                               display_json, llm_text, token_estimate, duration_ms, feedback, created_at, 0 AS depth
                          FROM ai_chat_session_nodes
                         WHERE node_id = ? AND user_id = ?
                        UNION ALL
                        SELECT p.node_id, p.session_id, p.parent_node_id, p.user_id, p.turn_id, p.node_type, p.visibility,
                               p.display_json, p.llm_text, p.token_estimate, p.duration_ms, p.feedback, p.created_at, b.depth + 1
                          FROM ai_chat_session_nodes p
                          JOIN branch b ON p.node_id = b.parent_node_id
                         WHERE p.user_id = ? AND b.depth < 512
                    )
                    SELECT node_id, session_id, parent_node_id, user_id, turn_id, node_type, visibility,
                           display_json, llm_text, token_estimate, duration_ms, feedback, created_at
                      FROM branch
                     ORDER BY depth DESC
                    """, (rs, rowNum) -> mapRow(rs), head.get(), ownerUserId, ownerUserId);
            // 防环兜底去重
            List<SessionNode> clean = new ArrayList<>(reversed.size());
            Set<String> seen = new HashSet<>();
            for (SessionNode n : reversed) {
                if (seen.add(n.nodeId())) {
                    clean.add(n);
                }
            }
            return clean;
        } catch (Exception e) {
            log.warn("[session-tree] 递归查询分支路径失败 sessionId={}: {}", sessionId, e.getMessage());
            return List.of();
        }
    }

    @Override
    public boolean createFork(String sourceSessionId, String targetSessionId, String cutoffNodeId, Long ownerUserId) {
        if (sourceSessionId == null || targetSessionId == null || ownerUserId == null) {
            return false;
        }
        String anchor = cutoffNodeId;
        if (anchor == null || anchor.isBlank()) {
            anchor = findHeadNodeId(sourceSessionId, ownerUserId).orElse(null);
        }
        if (anchor == null || anchor.isBlank()) {
            return false;
        }
        try {
            Integer owned = jdbcTemplate.queryForObject(
                    "SELECT COUNT(1) FROM ai_chat_session_nodes WHERE node_id = ? AND user_id = ?",
                    Integer.class, anchor.strip(), ownerUserId);
            if (owned == null || owned <= 0) {
                return false;
            }
            upsertHead(ownerUserId, targetSessionId.strip(), anchor.strip());
            return true;
        } catch (Exception e) {
            log.warn("[session-tree] 创建树状 Fork 失败 {} -> {}: {}", sourceSessionId, targetSessionId, e.getMessage());
            return false;
        }
    }

    @Override
    public List<SessionNode> findAllInSession(String sessionId, Long ownerUserId) {
        if (sessionId == null || sessionId.isBlank() || ownerUserId == null) {
            return List.of();
        }
        try {
            return jdbcTemplate.query("""
                    SELECT node_id, session_id, parent_node_id, user_id, turn_id, node_type, visibility,
                           display_json, llm_text, token_estimate, duration_ms, feedback, created_at
                      FROM ai_chat_session_nodes
                     WHERE session_id = ? AND user_id = ?
                     ORDER BY created_at ASC
                    """, (rs, rowNum) -> mapRow(rs), sessionId.strip(), ownerUserId);
        } catch (Exception e) {
            log.warn("[session-tree] 查询会话全部节点失败 sessionId={}: {}", sessionId, e.getMessage());
            return Collections.emptyList();
        }
    }

    @Override
    public boolean updateFeedbackByTurn(String turnId, String feedback, Long ownerUserId) {
        if (turnId == null || turnId.isBlank() || ownerUserId == null) {
            return false;
        }
        try {
            int updated = jdbcTemplate.update("""
                    UPDATE ai_chat_session_nodes
                       SET feedback = ?
                     WHERE turn_id = ? AND user_id = ? AND node_type = 'ASSISTANT'
                    """, feedback, turnId.strip(), ownerUserId);
            return updated > 0;
        } catch (Exception e) {
            log.warn("[session-tree] 更新节点反馈失败 turnId={}: {}", turnId, e.getMessage());
            return false;
        }
    }

    private void upsertHead(Long userId, String sessionId, String headNodeId) {
        jdbcTemplate.update("""
                INSERT INTO ai_chat_session_heads (user_id, session_id, head_node_id, updated_at)
                VALUES (?, ?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT (user_id, session_id)
                DO UPDATE SET head_node_id = EXCLUDED.head_node_id, updated_at = CURRENT_TIMESTAMP
                """, userId, sessionId, headNodeId);
    }

    private static SessionNode mapRow(ResultSet rs) throws SQLException {
        Timestamp ts = rs.getTimestamp("created_at");
        return new SessionNode(
                rs.getString("node_id"),
                rs.getString("session_id"),
                rs.getString("parent_node_id"),
                rs.getObject("user_id", Long.class),
                rs.getString("turn_id"),
                NodeType.valueOf(rs.getString("node_type")),
                Visibility.valueOf(rs.getString("visibility")),
                rs.getString("display_json"),
                rs.getString("llm_text"),
                rs.getInt("token_estimate"),
                rs.getObject("duration_ms", Integer.class),
                rs.getString("feedback"),
                ts != null ? ts.toLocalDateTime() : LocalDateTime.MIN);
    }
}
