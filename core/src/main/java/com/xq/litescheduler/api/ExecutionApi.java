package com.xq.litescheduler.api;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

/** 查询执行快照和处理历史，只允许取消尚未被领取的执行。 */
@RestController
public class ExecutionApi {

    private static final String selectExecution = """
            SELECT execution_id, job_id, job_name, scheduled_time, status, current_attempt, next_retry_time,
                   COALESCE(scheduled_time, created_at) AS triggered_at,
                   resource_id, program_arguments, timeout_seconds, max_attempts
            FROM job_execution
            """;
    private final JdbcClient jdbcClient;
    private final String token;

    /** 使用同一个 JDBC 客户端读取快照、锁定执行并处理取消。 */
    public ExecutionApi(JdbcClient jdbcClient, @Value("${console.token:}") String token) {
        this.jdbcClient = jdbcClient;
        this.token = token;
    }

    /** 按计划编号查询执行历史，返回小于上页末尾执行编号的一页记录。 */
    @GetMapping("/jobs/{jobId}/executions")
    public List<ExecutionView> History(@PathVariable long jobId,
                                       @RequestParam(defaultValue = "20") int limit,
                                       @RequestParam(required = false) Long beforeExecutionId) {
        JobApi.CheckPage(limit, beforeExecutionId);
        if (jobId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务编号必须为正数");
        }
        if (!jdbcClient.sql("SELECT EXISTS(SELECT 1 FROM scheduler_job WHERE job_id = ?)")
                .param(jobId).query(Boolean.class).single()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "计划不存在");
        }
        return jdbcClient.sql(selectExecution + """
                WHERE job_id = ? AND (? IS NULL OR execution_id < ?) ORDER BY execution_id DESC LIMIT ?
                """).params(jobId, beforeExecutionId, beforeExecutionId, limit).query(ExecutionView.class).list();
    }

    @Transactional(readOnly = true)
    public ExecutionDetails Get(long executionId) {
        return Get(executionId, null);
    }

    /** 按编号读取同一事务快照下的执行和各次处理结果。 */
    @GetMapping("/executions/{executionId}")
    @Transactional(readOnly = true)
    public ExecutionDetails Get(@PathVariable long executionId,
                                @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        ExecutionView execution = Read(executionId, false);
        List<AttemptView> attempts = jdbcClient.sql("""
                SELECT attempt_no, claimed_at, finished_at, result, error_message,
                       executor_id, node_id, exit_code, started_at, ended_at
                FROM job_attempt WHERE execution_id = ? ORDER BY attempt_no
                """).param(executionId).query(AttemptView.class).list();
        // 保留原有实例诊断接口，只有管理服务可以附带两路日志和文件清单。
        if (supplied == null || execution.resourceId() == null) return new ExecutionDetails(execution, attempts, List.of());
        AdminAccess.require(token, supplied);
        return new ExecutionDetails(execution, attempts, AttemptOutput.read(jdbcClient, executionId));
    }

    /** 只提前本轮重试的允许时间，下一次尝试和消息仍由持有分片的恢复控制器安排。 */
    @PostMapping("/executions/{executionId}/retry-now")
    @Transactional
    public ExecutionView RetryNow(@PathVariable long executionId,
                                  @RequestHeader(value = "X-Admin-Token", required = false) String supplied,
                                  @RequestBody JsonNode request) {
        AdminAccess.require(token, supplied);
        JsonNode expected = request.path("expectedAttempt");
        if (!expected.isIntegralNumber() || !expected.canConvertToInt() || expected.intValue() < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供正整数 expectedAttempt");
        }
        ExecutionView current = Read(executionId, true);
        if (!"RETRY_WAIT".equals(current.status()) || current.currentAttempt() != expected.intValue()
                || current.currentAttempt() >= current.maxAttempts() || current.nextRetryTime() == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "执行状态或尝试编号已变化，请重新查询");
        }
        jdbcClient.sql("""
                UPDATE job_execution SET next_retry_time = UTC_TIMESTAMP(6)
                WHERE execution_id = ? AND next_retry_time > UTC_TIMESTAMP(6)
                """).param(executionId).update();
        return Read(executionId, false);
    }

    /** 锁定指定执行后取消排队或业务重试。已取消时直接返回原结果。 */
    @PostMapping("/executions/{executionId}/cancel")
    @Transactional
    public ExecutionView Cancel(@PathVariable long executionId,
                                @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        ExecutionView execution = Read(executionId, true);
        if (execution.resourceId() != null) AdminAccess.require(token, supplied);
        if ("CANCELLED".equals(execution.status())) {
            return execution;
        }
        int changed = jdbcClient.sql("""
                UPDATE job_execution SET status = 'CANCELLED', next_retry_time = NULL
                WHERE execution_id = ? AND status IN ('WAITING', 'RETRY_WAIT')
                """).param(executionId).update();
        if (changed != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前执行状态不允许取消，请重新查询");
        }
        return Read(executionId, false);
    }

    /** 按编号读取快照，取消时加排他锁并等待在途领取或重试事务提交。 */
    private ExecutionView Read(long executionId, boolean lock) {
        if (executionId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "执行编号必须为正数");
        }
        String sql = selectExecution + " WHERE execution_id = ?";
        if (lock) {
            sql += " FOR UPDATE";
        }
        Optional<ExecutionView> execution = jdbcClient.sql(sql).param(executionId).query(ExecutionView.class).optional();
        if (execution.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "执行不存在");
        }
        return execution.get();
    }
}
