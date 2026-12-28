package com.xq.litescheduler.executor;

import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.program.AttemptFiles;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;

/** 在 MySQL 短事务中领取执行尝试，实例重启时重新生成执行器编号。 */
@Component
public class ExecutionTransaction {

    private final JdbcClient jdbcClient;
    private final String executorId = UUID.randomUUID().toString();
    @Autowired(required = false)
    private ClusterLeases cluster;
    @Autowired(required = false)
    private AttemptFiles files;
    private final int leaseSeconds;
    private final int maxRunSeconds;
    private final int retryBaseSeconds;

    /**
     * 设置事务客户端和执行租约参数。
     *
     * @param jdbcClient 参与 Spring 事务的数据库客户端
     * @param leaseSeconds 每次领取或续租的有效秒数
     * @param maxRunSeconds 从领取开始计算的最长运行秒数
     * @param retryBaseSeconds 首次业务重试的基础等待秒数
     */
    public ExecutionTransaction(JdbcClient jdbcClient,
                                @Value("${litescheduler.executor.lease-seconds:30}") int leaseSeconds,
                                @Value("${litescheduler.executor.max-run-seconds:300}") int maxRunSeconds,
                                @Value("${litescheduler.executor.retry-base-seconds:5}") int retryBaseSeconds) {
        if (leaseSeconds <= 0 || maxRunSeconds <= 0 || retryBaseSeconds <= 0) {
            throw new IllegalArgumentException("执行租约、最长运行时间和业务重试基础间隔必须为正数");
        }
        this.jdbcClient = jdbcClient;
        this.leaseSeconds = leaseSeconds;
        this.maxRunSeconds = maxRunSeconds;
        this.retryBaseSeconds = retryBaseSeconds;
    }

    public String ExecutorId() {
        return executorId;
    }

    /** 启动消费前检查执行和尝试表，防止旧库收到消息后陷入等待。无入参，无返回值。 */
    public void CheckSchema() {
        jdbcClient.sql("""
                SELECT e.execution_id, e.job_id, e.job_name, e.scheduled_time, e.status, e.current_attempt,
                       e.shard_id, e.next_retry_time, e.resource_id, e.program_arguments, e.program_claim,
                       e.max_attempts, e.timeout_seconds, a.execution_id, a.attempt_no, a.shard_id, a.executor_id,
                       a.node_id, a.exit_code, a.started_at, a.ended_at,
                       a.delivery_token, a.claimed_at, a.lease_until, a.max_run_until, a.finished_at, a.result, a.error_message,
                       o.message_id, o.execution_id, o.attempt_no
                FROM job_execution e, job_attempt a, job_outbox o LIMIT 0
                """).query().listOfRows();
    }

    /**
     * 只有成功将当前尝试从 WAITING 改为 RUNNING 的实例才登记租约并取出原始快照。
     *
     * @param message 队列收到的执行消息
     * @param deliveryToken 本次投递的唯一凭证，数据库重查时沿用，队列重投时更新
     * @return 事务提交后可执行的快照，旧消息或重复投递返回空
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<JobExecution> Claim(ExecutionMessage message, UUID deliveryToken) {
        return Claim(message, deliveryToken, () -> false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<JobExecution> Claim(ExecutionMessage message, UUID deliveryToken, BooleanSupplier programReady) {
        boolean program = jdbcClient.sql("""
                SELECT e.resource_id IS NOT NULL FROM job_outbox o JOIN job_execution e USING (execution_id)
                WHERE o.message_id = ? AND o.execution_id = ? AND o.attempt_no = ?
                """).params(message.messageId(), message.executionId(), message.attemptNo()).query(Boolean.class)
                .optional().orElseThrow(() -> new InvalidExecutionMessageException("三个编号与 job_outbox 不匹配"));
        if (program && !programReady.getAsBoolean()) {
            // 重新交回原待发消息，避免持续 nack 触发队列投递上限。迟到的确认不能覆盖这次延期。
            jdbcClient.sql("""
                    UPDATE job_outbox o JOIN job_execution e USING (execution_id)
                    SET o.status = 'PENDING', o.next_send_at = UTC_TIMESTAMP(6) + INTERVAL 1 SECOND,
                        o.lease_until = NULL, o.claim_token = NULL, o.sent_at = NULL
                    WHERE o.message_id = ? AND e.status = 'WAITING' AND e.current_attempt = o.attempt_no
                      AND o.status IN ('SENT', 'CLAIMED')
                    """).param(message.messageId()).update();
            return Optional.empty();
        }
        // 竞争未命中后锁定并重读已提交状态，仍在等待本次尝试时重新领取。
        while (true) {
            int updated = jdbcClient.sql("""
                    UPDATE job_execution SET status = 'RUNNING',
                        program_claim = IF(resource_id IS NULL, 0, current_attempt)
                    WHERE execution_id = ? AND status = 'WAITING' AND current_attempt = ?
                    """).params(message.executionId(), message.attemptNo()).update();
            if (updated == 1) {
                break;
            }
            Optional<Boolean> waiting = jdbcClient.sql("""
                    SELECT status = 'WAITING' AND current_attempt = ?
                    FROM job_execution WHERE execution_id = ? FOR UPDATE
                    """).params(message.attemptNo(), message.executionId()).query(Boolean.class).optional();
            if (waiting.isEmpty()) {
                throw new InvalidExecutionMessageException("job_outbox 对应的执行不存在");
            }
            if (!waiting.get()) {
                // 只有本次投递提交后丢失响应，才允许取回原快照。普通重投使用新凭证。
                boolean committed = jdbcClient.sql("""
                        SELECT EXISTS (SELECT 1 FROM job_attempt
                                       WHERE execution_id = ? AND attempt_no = ? AND executor_id = ?
                                         AND delivery_token = ? AND finished_at IS NULL)
                        """).params(message.executionId(), message.attemptNo(), executorId, deliveryToken.toString())
                        .query(Boolean.class).single();
                if (committed && IsActive(message)) {
                    return Optional.of(ReadSnapshot(message.executionId(), deliveryToken));
                }
                return Optional.empty();
            }
        }
        jdbcClient.sql("""
                INSERT INTO job_attempt (execution_id, attempt_no, shard_id, node_id, executor_id, delivery_token,
                                         claimed_at, lease_until, max_run_until)
                SELECT execution_id, current_attempt, shard_id, ?, ?, ?, UTC_TIMESTAMP(6),
                       TIMESTAMPADD(SECOND, LEAST(?, COALESCE(timeout_seconds, ?)), UTC_TIMESTAMP(6)),
                       TIMESTAMPADD(SECOND, COALESCE(timeout_seconds, ?), UTC_TIMESTAMP(6))
                FROM job_execution WHERE execution_id = ?
                """).params(cluster == null ? null : cluster.NodeId(), executorId, deliveryToken.toString(),
                leaseSeconds, maxRunSeconds, maxRunSeconds, message.executionId()).update();
        if (program && files != null) files.reserve(message.executionId(), message.attemptNo());
        return Optional.of(ReadSnapshot(message.executionId(), deliveryToken));
    }

    /** 按执行编号读取调度时的快照，返回原任务和原计划时间。 */
    private JobExecution ReadSnapshot(long executionId, UUID deliveryToken) {
        return jdbcClient.sql("""
                SELECT job_id, job_name, COALESCE(scheduled_time,created_at) AS scheduled_time,
                       resource_id, program_arguments FROM job_execution WHERE execution_id = ?
                """).param(executionId).query(new RowMapper<JobExecution>() {
            /** 将结果集当前行的 UTC 计划时间还原为执行快照，行号由 JDBC 提供。 */
            @Override
            public JobExecution mapRow(ResultSet resultSet, int rowNumber) throws SQLException {
                LocalDateTime scheduledTime = resultSet.getObject("scheduled_time", LocalDateTime.class);
                return new JobExecution(resultSet.getLong("job_id"), resultSet.getString("job_name"),
                        scheduledTime.toInstant(ZoneOffset.UTC), resultSet.getObject("resource_id", Long.class),
                        resultSet.getString("program_arguments"), resultSet.getObject("resource_id") == null ? null : deliveryToken);
            }
        }).single();
    }

    /** 在领取事务回滚后核对消息，数据库已登记相同执行和尝试编号时返回 true。 */
    public boolean AttemptExists(ExecutionMessage message) {
        return jdbcClient.sql("""
                SELECT EXISTS (SELECT 1 FROM job_attempt WHERE execution_id = ? AND attempt_no = ?)
                """).params(message.executionId(), message.attemptNo()).query(Boolean.class).single();
    }

    /**
     * 按执行、尝试的顺序锁定当前记录。等到两把锁都拿到后，再用下一条语句的数据库时间判断租约。
     *
     * @param message 本轮消息
     * @param program 回写进程结果时为 true，模拟成功时为 false，续租或无进程结果的失败传 null
     * @return 本实例仍持有未结束的当前尝试时返回 true，尚未检查到期时间
     */
    private boolean LockCurrentAttempt(ExecutionMessage message, Boolean program) {
        boolean running = jdbcClient.sql("""
                SELECT status = 'RUNNING' AND current_attempt = ?
                       AND (? IS NULL OR (resource_id IS NOT NULL) = ?)
                FROM job_execution WHERE execution_id = ? FOR UPDATE
                """).params(message.attemptNo(), program, program, message.executionId())
                .query(Boolean.class).optional().orElse(false);
        if (!running) {
            return false;
        }
        return jdbcClient.sql("""
                SELECT executor_id = ? AND finished_at IS NULL
                FROM job_attempt WHERE execution_id = ? AND attempt_no = ? FOR UPDATE
                """).params(executorId, message.executionId(), message.attemptNo())
                .query(Boolean.class).optional().orElse(false);
    }

    /**
     * 按数据库已提交状态核对本轮执行权。
     *
     * @param message 本轮消息
     * @return 当前执行、尝试、实例和两个截止时间都有效时返回 true
     */
    public boolean IsActive(ExecutionMessage message) {
        return RemainingLeaseMicros(message) > 0;
    }

    /** 按本轮消息核对执行权，返回数据库确认的剩余微秒数，失效时为 0。 */
    public long RemainingLeaseMicros(ExecutionMessage message) {
        return jdbcClient.sql("""
                SELECT GREATEST(0, TIMESTAMPDIFF(MICROSECOND, UTC_TIMESTAMP(6), LEAST(a.lease_until, a.max_run_until)))
                FROM job_execution e JOIN job_attempt a
                  ON e.execution_id = a.execution_id AND e.current_attempt = a.attempt_no
                WHERE e.execution_id = ? AND e.status = 'RUNNING' AND a.attempt_no = ?
                  AND a.executor_id = ? AND a.finished_at IS NULL
                """).params(message.executionId(), message.attemptNo(), executorId).query(Long.class).optional().orElse(0L);
    }

    /**
     * 在最长运行期限内延长仍有效的执行租约。
     *
     * @param message 需要续租的消息
     * @return 续租成功或已达到上限但仍有效时返回 true
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean Renew(ExecutionMessage message) {
        if (!LockCurrentAttempt(message, null)) {
            return false;
        }
        int updated = jdbcClient.sql("""
                UPDATE job_attempt
                SET lease_until = LEAST(max_run_until, UTC_TIMESTAMP(6) + INTERVAL ? SECOND)
                WHERE execution_id = ? AND attempt_no = ?
                  AND lease_until > UTC_TIMESTAMP(6) AND max_run_until > UTC_TIMESTAMP(6)
                """).params(leaseSeconds, message.executionId(), message.attemptNo()).update();
        // 截止时间已封顶时，部分 JDBC 配置只返回实际改变的行数。
        return updated == 1 || IsActive(message);
    }

    /**
     * 同一事务内结束当前尝试并更新执行，两项写入一起提交。
     *
     * @param message 本轮消息
     * @param failure 业务异常，成功时为空
     * @return 写回成功返回 true，执行权失效时返回 false
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean Finish(ExecutionMessage message, Throwable failure) {
        if (!LockCurrentAttempt(message, failure == null ? Boolean.FALSE : null)) {
            return false;
        }
        return Complete(message.executionId(), message.attemptNo(), failure, false, null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean finishProgram(ExecutionMessage message, ProgramResult result) {
        if (!LockCurrentAttempt(message, true)) return false;
        Throwable failure = result.exitCode() == 0 ? null :
                new IllegalStateException("Python 程序退出码 " + result.exitCode());
        return Complete(message.executionId(), message.attemptNo(), failure, false, result);
    }

    /** 输入已锁定的执行编号 executionId 和当前尝试号 attemptNo，超时结果落库才返回 true。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean Timeout(long executionId, int attemptNo) {
        return Complete(executionId, attemptNo, new IllegalStateException("执行租约超时"), true, null);
    }

    /** 按执行编号、尝试号、失败原因和超时标记结束已锁定的尝试，返回是否成功写回。 */
    private boolean Complete(long executionId, int attemptNo, Throwable failure, boolean timedOut, ProgramResult process) {
        String attemptResult = "SUCCESS";
        String executionStatus = "SUCCESS";
        Long retryDelayMicros = null;
        String error = null;
        if (failure != null) {
            attemptResult = "FAILED";
            error = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
            int maxAttempts = jdbcClient.sql("SELECT max_attempts FROM job_execution WHERE execution_id = ?")
                    .param(executionId).query(Integer.class).single();
            if (failure instanceof IllegalArgumentException || attemptNo >= maxAttempts) {
                executionStatus = "FAILED";
            } else {
                executionStatus = "RETRY_WAIT";
                int jitterMillis = ThreadLocalRandom.current().nextInt(1, 501);
                retryDelayMicros = retryBaseSeconds * 1_000_000L * attemptNo + jitterMillis * 1000L;
            }
        }
        String leaseCondition = "lease_until > UTC_TIMESTAMP(6) AND max_run_until > UTC_TIMESTAMP(6)";
        if (timedOut) {
            leaseCondition = "lease_until <= UTC_TIMESTAMP(6)";
        }
        int finished = jdbcClient.sql("""
                UPDATE job_attempt SET finished_at = UTC_TIMESTAMP(6), result = ?, error_message = LEFT(?, 512),
                    exit_code = ?, started_at = ?, ended_at = ?
                WHERE execution_id = ? AND attempt_no = ? AND finished_at IS NULL AND
                """ + leaseCondition).params(attemptResult, error, process == null ? null : process.exitCode(),
                process == null ? null : ProgramResult.time(process.startedAt()),
                process == null ? null : ProgramResult.time(process.endedAt()), executionId, attemptNo).update();
        if (finished == 0) {
            return false;
        }
        int updated = jdbcClient.sql("""
                UPDATE job_execution e JOIN job_attempt a
                  ON e.execution_id = a.execution_id AND e.current_attempt = a.attempt_no
                SET e.status = ?, e.next_retry_time = TIMESTAMPADD(MICROSECOND, ?, a.finished_at)
                WHERE e.execution_id = ? AND e.status = 'RUNNING' AND e.current_attempt = ?
                """).params(executionStatus, retryDelayMicros, executionId, attemptNo).update();
        if (updated != 1) {
            throw new IllegalStateException("执行状态写回失败，回滚本次尝试结果");
        }
        return true;
    }

    /** 返回每次续租前最多等待的毫秒数，按较短期限的三分之一计算。无入参。 */
    public long RenewalIntervalMillis() {
        return Math.min(leaseSeconds, maxRunSeconds) * 1000L / 3;
    }
}
