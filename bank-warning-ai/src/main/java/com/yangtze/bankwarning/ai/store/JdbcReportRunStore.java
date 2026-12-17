package com.yangtze.bankwarning.ai.store;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.util.Optional;

/**
 * 基于 JDBC 的报告工作流运行状态存储。
 *
 * 启动时自举建表（与 migration/V9 脚本一致）；同一 task 只能有一个
 * 活动（PENDING/RUNNING）运行，用 PostgreSQL 部分唯一索引保证。
 *
 * <p><b>行级可见性约定</b>：所有语句都用 {@code (user_id = ? OR ... IS NULL)} 表达
 * 「传 null = 管理员，不加用户过滤」，与 MyBatis 侧
 * {@code #{userId, jdbcType=BIGINT}} 的语义一致。
 *
 * <p><b>那个 {@code CAST(? AS BIGINT)} 不能删</b>：pgjdbc 对「无类型」的 NULL 参数
 * 会以 OID 0（unspecified）下发，而 PostgreSQL 无法据此推断 {@code $n IS NULL}
 * 里 {@code $n} 的类型，会直接抛
 * {@code PSQLException: 错误: 无法确定参数 $n 的数据类型}。
 * 显式 CAST 后服务端即可完成推断；MyBatis 侧靠显式 jdbcType 达到同样效果。
 * 历史上这里没有 CAST 却一直没暴露 —— 因为管理员权限曾被
 * {@code SecurityUtils} 错判成普通用户，dataFilter 永远非 null，走了 {@code user_id = ?} 那一支。
 */
@Component
public class JdbcReportRunStore implements ReportRunStore {

    private static final Logger log = LoggerFactory.getLogger(JdbcReportRunStore.class);

    private static final String SELECT_COLUMNS =
            "id, run_id, task_id, user_id, status, current_step, step_states_json, context_json, "
                    + "last_error, report_file_name, created_at, started_at, updated_at, completed_at ";

    private final JdbcTemplate jdbcTemplate;
    private volatile boolean leaseColumnEnsured;

    public JdbcReportRunStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private void ensureLeaseColumn() {
        if (leaseColumnEnsured) {
            return;
        }
        try {
            jdbcTemplate.execute(
                    "ALTER TABLE ai_report_runs ADD COLUMN IF NOT EXISTS lease_expires_at TIMESTAMP");
            leaseColumnEnsured = true;
        } catch (Exception e) {
            log.debug("[report-runs] ensure lease_expires_at skipped: {}", e.getMessage());
        }
    }

    @PostConstruct
    public void init() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS ai_report_runs (
                    id BIGSERIAL PRIMARY KEY,
                    run_id VARCHAR(64) NOT NULL,
                    task_id VARCHAR(128) NOT NULL,
                    user_id BIGINT,
                    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
                    current_step INT NOT NULL DEFAULT -1,
                    step_states_json TEXT,
                    context_json TEXT,
                    last_error TEXT,
                    report_file_name VARCHAR(512),
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    started_at TIMESTAMP,
                    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    completed_at TIMESTAMP
                )""");
        jdbcTemplate.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_report_runs_run_id ON ai_report_runs(run_id)");
        jdbcTemplate.execute(
                "CREATE INDEX IF NOT EXISTS idx_ai_report_runs_task_id ON ai_report_runs(task_id)");
        // 同一 task 同一时刻只允许一个 PENDING/RUNNING 运行
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS uq_ai_report_runs_active_task
                    ON ai_report_runs(task_id) WHERE status IN ('PENDING', 'RUNNING')
                """);
        // 多实例安全租约列（幂等升级，老库无缝兼容）
        ensureLeaseColumn();
        log.info("[report-runs] ai_report_runs 表已就绪");
    }

    @Override
    public ReportRun create(String runId, String taskId, Long userId,
                            String stepStatesJson, String contextJson) {
        jdbcTemplate.update("""
                INSERT INTO ai_report_runs(run_id, task_id, user_id, status, current_step, step_states_json, context_json)
                VALUES (?, ?, ?, ?, -1, ?, ?)
                """, runId, taskId, userId, STATUS_PENDING, stepStatesJson, contextJson);
        return findByRunId(runId, userId).orElseThrow();
    }

    @Override
    public Optional<ReportRun> findLatestByTaskId(String taskId, Long userId) {
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLUMNS
                        + "FROM ai_report_runs WHERE task_id = ? AND (user_id = ? OR CAST(? AS BIGINT) IS NULL) "
                        + "ORDER BY id DESC LIMIT 1",
                ROW_MAPPER, taskId, userId, userId).stream().findFirst();
    }

    private Optional<ReportRun> findByRunId(String runId, Long userId) {
        return jdbcTemplate.query(
                "SELECT " + SELECT_COLUMNS
                        + "FROM ai_report_runs WHERE run_id = ? AND (user_id = ? OR CAST(? AS BIGINT) IS NULL) LIMIT 1",
                ROW_MAPPER, runId, userId, userId).stream().findFirst();
    }

    @Override
    public boolean claimRunning(String runId, Long userId) {
        ensureLeaseColumn();
        return jdbcTemplate.update("""
                UPDATE ai_report_runs
                   SET status = ?, started_at = COALESCE(started_at, CURRENT_TIMESTAMP),
                       lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '15 minutes',
                       updated_at = CURRENT_TIMESTAMP
                 WHERE run_id = ? AND status IN (?, ?) AND (user_id = ? OR CAST(? AS BIGINT) IS NULL)
                """, STATUS_RUNNING, runId, STATUS_PENDING, STATUS_FAILED, userId, userId) > 0;
    }

    @Override
    public void updateProgress(String runId, Long userId, int currentStep,
                               String stepStatesJson, String contextJson) {
        ensureLeaseColumn();
        jdbcTemplate.update("""
                UPDATE ai_report_runs
                   SET current_step = ?, step_states_json = ?, context_json = ?,
                       lease_expires_at = CURRENT_TIMESTAMP + INTERVAL '15 minutes',
                       updated_at = CURRENT_TIMESTAMP
                 WHERE run_id = ? AND status = ? AND (user_id = ? OR CAST(? AS BIGINT) IS NULL)
                """, currentStep, stepStatesJson, contextJson, runId, STATUS_RUNNING, userId, userId);
    }

    @Override
    public void renewLease(String runId, Long userId, int leaseMinutes) {
        ensureLeaseColumn();
        int safeMinutes = Math.max(1, Math.min(leaseMinutes, 120));
        jdbcTemplate.update("""
                UPDATE ai_report_runs
                   SET lease_expires_at = CURRENT_TIMESTAMP + (? * INTERVAL '1 minute'),
                       updated_at = CURRENT_TIMESTAMP
                 WHERE run_id = ? AND status = ? AND (user_id = ? OR CAST(? AS BIGINT) IS NULL)
                """, safeMinutes, runId, STATUS_RUNNING, userId, userId);
    }

    @Override
    public void markFailed(String runId, Long userId, String error) {
        ensureLeaseColumn();
        jdbcTemplate.update("""
                UPDATE ai_report_runs
                   SET status = ?, last_error = ?, lease_expires_at = NULL, completed_at = CURRENT_TIMESTAMP,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE run_id = ? AND status = ? AND (user_id = ? OR CAST(? AS BIGINT) IS NULL)
                """, STATUS_FAILED, error, runId, STATUS_RUNNING, userId, userId);
    }

    @Override
    public void markFinished(String runId, Long userId, String reportFileName) {
        ensureLeaseColumn();
        jdbcTemplate.update("""
                UPDATE ai_report_runs
                   SET status = ?, report_file_name = ?, lease_expires_at = NULL, completed_at = CURRENT_TIMESTAMP,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE run_id = ? AND status = ? AND (user_id = ? OR CAST(? AS BIGINT) IS NULL)
                """, STATUS_FINISHED, reportFileName, runId, STATUS_RUNNING, userId, userId);
    }

    @Override
    public int markStaleRunsFailed(String error) {
        ensureLeaseColumn();
        // 多实例安全：仅回收无租约（旧数据）或租约已过期的遗留 RUNNING 任务，绝不误杀其他活跃副本的运行中任务
        return jdbcTemplate.update("""
                UPDATE ai_report_runs
                   SET status = ?, last_error = ?, lease_expires_at = NULL, completed_at = CURRENT_TIMESTAMP,
                       updated_at = CURRENT_TIMESTAMP
                 WHERE status = ?
                   AND (lease_expires_at IS NULL OR lease_expires_at < CURRENT_TIMESTAMP)
                """, STATUS_FAILED, error, STATUS_RUNNING);
    }

    private static final RowMapper<ReportRun> ROW_MAPPER = (rs, rowNum) -> new ReportRun(
            rs.getLong("id"),
            rs.getString("run_id"),
            rs.getString("task_id"),
            rs.getObject("user_id") == null ? null : rs.getLong("user_id"),
            rs.getString("status"),
            rs.getInt("current_step"),
            rs.getString("step_states_json"),
            rs.getString("context_json"),
            rs.getString("last_error"),
            rs.getString("report_file_name"),
            stringify(rs.getTimestamp("created_at")),
            stringify(rs.getTimestamp("started_at")),
            stringify(rs.getTimestamp("updated_at")),
            stringify(rs.getTimestamp("completed_at")));

    private static String stringify(Timestamp value) {
        return value == null ? null : value.toLocalDateTime().toString();
    }
}
