package com.xq.litescheduler;

import com.xq.litescheduler.controller.RecoveryController;
import com.xq.litescheduler.execution.service.ExecutionService;
import com.xq.litescheduler.controller.RecoveryCandidate;
import com.xq.litescheduler.controller.RecoveryTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.executor.ExecutionMessage;
import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.executor.ProgramResult;
import com.xq.litescheduler.leader.ClusterCoordinator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 通过真实领取、恢复扫描和迟到结果核对一次执行的生命周期。 */
@SpringBootTest(properties = {"litescheduler.dispatch.enabled=false", "litescheduler.background.enabled=false",
        "litescheduler.recovery.batch-size=1"})
@EnabledIfSystemProperty(named = "cluster.test.mysql", matches = "true")
@Transactional
class RecoveryTests {

    private final JdbcClient jdbcClient;
    private final ClusterCoordinator coordinator;
    private final RecoveryController controller;
    private final ExecutionTransaction executor;
    private final RecoveryTransaction recovery;
    private final ClusterLeases leases;
    private final ExecutionService executions;
    private final ExecutionMessage message = new ExecutionMessage(701, 42, 1);

    @Autowired
    RecoveryTests(JdbcClient jdbcClient, ClusterCoordinator coordinator, RecoveryController controller,
                  ExecutionTransaction executor, RecoveryTransaction recovery, ClusterLeases leases,
                  ExecutionService executions) {
        this.jdbcClient = jdbcClient;
        this.coordinator = coordinator;
        this.controller = controller;
        this.executor = executor;
        this.recovery = recovery;
        this.leases = leases;
        this.executions = executions;
    }

    /** 在独立空库中为分片 3 准备一条已发布的执行，数据随用例回滚。 */
    @BeforeEach
    void prepare() {
        coordinator.heartbeat();
        coordinator.distribute();
        jdbcClient.sql("""
                INSERT INTO job_execution (execution_id, job_id, job_name, scheduled_time,
                                           status, current_attempt, shard_id, created_at)
                VALUES (42, 1, '提醒', UTC_DATE(), 'WAITING', 1, 3, UTC_TIMESTAMP())
                """).update();
        jdbcClient.sql("""
                INSERT INTO job_outbox (message_id, execution_id, attempt_no, status, created_at, sent_at)
                VALUES (701, 42, 1, 'SENT', UTC_TIMESTAMP(), UTC_TIMESTAMP())
                """).update();
    }

    /** 续租成功时跳过，租约到期后按首次业务失败处理，旧执行器再提交也不能成功。 */
    @Test
    @DisplayName("仅将已过期的当前尝试标为超时，拒绝旧执行器的迟到结果")
    void expireOnlyTheCurrentUnfinishedAttempt() {
        assertThat(executor.claim(message, UUID.randomUUID())).isPresent();
        assertThat(executor.renew(message)).isTrue();
        controller.recover();
        assertThat(executor.isActive(message)).isTrue();
        jdbcClient.sql("UPDATE job_attempt SET lease_until = UTC_TIMESTAMP(6) WHERE execution_id = 42").update();
        controller.recover();
        assertThat(executor.finish(message, null)).isFalse();
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM job_execution e JOIN job_attempt a ON e.execution_id = a.execution_id
                WHERE e.execution_id = 42 AND e.status = 'RETRY_WAIT' AND e.current_attempt = 1
                  AND a.result = 'FAILED' AND a.error_message LIKE '%超时%'
                  AND TIMESTAMPDIFF(MICROSECOND, a.finished_at, e.next_retry_time) BETWEEN 5001000 AND 5500000
                """).query(Integer.class).single()).isOne();
    }

    /** 单次程序的租约到期后直接失败，扫描和迟到的成功都不能重新打开它。 */
    @Test
    @DisplayName("单次程序租约到期后，重复恢复和迟到结果不能重新打开执行")
    void expiredProgramUsesItsOriginalAttemptLimit() {
        jdbcClient.sql("""
                UPDATE job_execution SET resource_id=9, program_arguments=JSON_ARRAY('日报'),
                    timeout_seconds=5, max_attempts=1 WHERE execution_id=42
                """).update();
        executor.claim(message, UUID.randomUUID(), () -> true).orElseThrow();
        jdbcClient.sql("UPDATE job_attempt SET lease_until=UTC_TIMESTAMP(6) WHERE execution_id=42").update();
        controller.recover();
        controller.recover();
        assertThat(executor.finishProgram(message, new ProgramResult(0, 1, 2))).isFalse();
        assertThat(status()).isEqualTo("FAILED");
        assertThat(executions.getExecution(42).attempts()).singleElement().satisfies(a -> {
            assertThat(a.errorMessage()).contains("超时");
            assertThat(a.exitCode()).isNull();
            assertThat(a.attemptDurationMillis()).isNotNegative();
            assertThat(a.durationMillis()).isNull();
        });
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox WHERE execution_id=42")
                .query(Long.class).single()).isOne();
    }

    /** 业务失败后到期再发新消息，第三次超时直接失败，不能继续生成第四条消息。 */
    @Test
    @DisplayName("同一执行最多重试两次，第三次超时后不再产生消息")
    void retryTheSameExecutionAtMostTwice() {
        ExecutionMessage current = message;
        // 第一次和第二次领取后模拟临时故障，分别使对应的重试时间到期。
        for (int attemptNo = 1; attemptNo <= 2; attemptNo++) {
            assertThat(executor.claim(current, UUID.randomUUID())).isPresent();
            assertThat(executor.finish(current, new RuntimeException("临时故障"))).isTrue();
            controller.recover();
            assertThat(status()).isEqualTo("RETRY_WAIT");
            jdbcClient.sql("UPDATE job_execution SET next_retry_time = UTC_TIMESTAMP(6) WHERE execution_id = 42").update();
            controller.recover();
            controller.recover();
            assertThat(status()).isEqualTo("WAITING");
            assertThat(executor.claim(current, UUID.randomUUID())).isEmpty();
            current = jdbcClient.sql("""
                    SELECT message_id, execution_id, attempt_no FROM job_outbox
                    WHERE execution_id = 42 AND attempt_no = ? AND status = 'PENDING' AND failure_count = 0
                    """).param(attemptNo + 1).query(ExecutionMessage.class).single();
            assertThat(current.messageId()).isNotEqualTo(message.messageId());
        }
        assertThat(executor.claim(current, UUID.randomUUID())).isPresent();
        jdbcClient.sql("UPDATE job_attempt SET lease_until = UTC_TIMESTAMP(6) WHERE execution_id = 42 AND attempt_no = 3")
                .update();
        controller.recover();
        assertThat(status()).isEqualTo("FAILED");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox WHERE execution_id = 42")
                .query(Integer.class).single()).isEqualTo(3);
    }

    /** 返回本例执行的当前状态。 */
    private String status() {
        return jdbcClient.sql("SELECT status FROM job_execution WHERE execution_id = 42").query(String.class).single();
    }

    /** 从捕获的日志 output 确认不同页都能告警，排队不会消耗业务尝试次数。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("跨页发现长时间等待和缺失消息时只告警，不消耗尝试次数")
    void reportQueueProblemsWithoutRetrying(CapturedOutput output) {
        jdbcClient.sql("UPDATE job_outbox SET sent_at = UTC_TIMESTAMP() - INTERVAL 1 DAY WHERE message_id = 701")
                .update();
        jdbcClient.sql("""
                INSERT INTO job_execution (execution_id, job_id, job_name, scheduled_time, status,
                                           current_attempt, shard_id, created_at)
                VALUES (43, 2, '缺消息', UTC_DATE(), 'WAITING', 1, 3, UTC_TIMESTAMP())
                """).update();
        controller.checkWaiting();
        assertThat(output.getOut()).contains("长时间未领取，executionId=42", "缺少待发消息，executionId=43");
        assertThat(status()).isEqualTo("WAITING");
        assertThat(jdbcClient.sql("SELECT current_attempt FROM job_execution WHERE execution_id = 42")
                .query(Integer.class).single()).isOne();
    }

    /** 重试和取消都必须重新检查数据库中的当前状态，失效任期不得提交。 */
    @Test
    @DisplayName("恢复操作拒绝过期分片任期和已取消的执行")
    void fenceStaleRecoveryAndRespectCancellation() {
        assertThat(executor.claim(message, UUID.randomUUID())).isPresent();
        assertThat(executor.finish(message, new RuntimeException("临时故障"))).isTrue();
        jdbcClient.sql("UPDATE job_execution SET next_retry_time = UTC_TIMESTAMP(6) WHERE execution_id = 42").update();
        ShardLease stale = leases.owned().get(3);
        RecoveryCandidate candidate = new RecoveryCandidate(42, 1, executions.getExecution(42).execution().nextRetryTime());
        jdbcClient.sql("UPDATE scheduler_shard SET epoch = epoch + 1 WHERE shard_id = 3").update();
        assertThat(recovery.retry(stale, candidate)).isFalse();
        assertThat(executions.cancelExecution(42).status()).isEqualTo("CANCELLED");
        assertThat(recovery.retry(leases.owned().get(3), candidate)).isFalse();
        assertThat(executor.claim(message, UUID.randomUUID())).isEmpty();
        assertThat(executions.getExecution(42).attempts()).hasSize(1);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox WHERE execution_id = 42")
                .query(Integer.class).single()).isOne();
    }

    /** 候选扫描后，尝试号、允许重试时间或剩余机会发生变化都不能安排新消息。 */
    @Test
    @DisplayName("提交重试前复核尝试编号、重试时刻和剩余次数")
    void recheckAttemptAndDeadlineBeforeRetrying() {
        ShardLease shard = leases.owned().get(3);
        jdbcClient.sql("""
                UPDATE job_execution SET status = 'RETRY_WAIT', current_attempt = 2, next_retry_time = UTC_DATE()
                WHERE execution_id = 42
                """).update();
        LocalDateTime due = executions.getExecution(42).execution().nextRetryTime();
        assertThat(recovery.retry(shard, new RecoveryCandidate(42, 1, due))).isFalse();
        jdbcClient.sql("""
                UPDATE job_execution SET next_retry_time = UTC_TIMESTAMP(6) + INTERVAL 1 DAY WHERE execution_id = 42
                """).update();
        assertThat(recovery.retry(shard, new RecoveryCandidate(42, 2, due))).isFalse();
        jdbcClient.sql("""
                UPDATE job_execution SET current_attempt = 3, next_retry_time = UTC_DATE() WHERE execution_id = 42
                """).update();
        assertThat(recovery.retry(shard, new RecoveryCandidate(42, 3, due))).isFalse();
        assertThat(status()).isEqualTo("RETRY_WAIT");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox WHERE execution_id = 42")
                .query(Integer.class).single()).isOne();
    }

    /** 独立连接占用一条执行时，恢复事务跳过它，同分片的其他执行仍可重试。 */
    @Test
    @DisplayName("跳过被锁定的执行，同一分片的其他到期执行仍能重试")
    void skipLockedExecutionAndRetryAnother(@Autowired DataSource dataSource) throws SQLException {
        ShardLease shard = leases.owned().get(3);
        jdbcClient.sql("""
                UPDATE job_execution SET status = 'RETRY_WAIT', next_retry_time = UTC_DATE() WHERE execution_id = 42
                """).update();
        LocalDateTime due = executions.getExecution(42).execution().nextRetryTime();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO job_execution (execution_id, job_id, job_name, scheduled_time, status,
                                               current_attempt, shard_id, created_at, next_retry_time)
                    VALUES (43, 2, '占用中', UTC_DATE(), 'RETRY_WAIT', 1, 3, UTC_TIMESTAMP(), UTC_DATE())
                    """)) {
                statement.executeUpdate();
                assertThat(recovery.retry(shard, new RecoveryCandidate(43, 1, due))).isFalse();
                assertThat(recovery.retry(shard, new RecoveryCandidate(42, 1, due))).isTrue();
            } finally {
                connection.rollback();
            }
        }
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM job_execution e JOIN job_outbox o
                  ON e.execution_id = o.execution_id AND e.current_attempt = o.attempt_no
                WHERE e.execution_id = 42 AND e.status = 'WAITING' AND e.current_attempt = 2
                  AND e.next_retry_time IS NULL AND o.status = 'PENDING'
                """).query(Integer.class).single()).isOne();
    }

    /** 取消排队执行后，即使原消息被重新投递也不得启动业务。 */
    @Test
    @DisplayName("取消后重投原消息也不创建尝试")
    void cancelBeforeClaimPreservesTheOriginalMessage() {
        assertThat(executions.cancelExecution(42).status()).isEqualTo("CANCELLED");
        assertThat(executor.claim(message, UUID.randomUUID())).isEmpty();
        assertThat(executions.getExecution(42).attempts()).isEmpty();
    }

    /** 分页上限为一，同一秒到期的两条记录都要得到本轮检查。 */
    @Test
    @DisplayName("同一时刻到期的多条执行跨页后均能安排重试")
    void visitEveryRetryPageWithTiedDeadlines() {
        jdbcClient.sql("""
                UPDATE job_execution SET status = 'RETRY_WAIT', next_retry_time = UTC_DATE()
                WHERE execution_id = 42
                """).update();
        jdbcClient.sql("""
                INSERT INTO job_execution (execution_id, job_id, job_name, scheduled_time, status,
                                           current_attempt, shard_id, created_at, next_retry_time)
                VALUES (43, 2, '第二页', UTC_DATE(), 'RETRY_WAIT', 1, 3, UTC_TIMESTAMP(), UTC_DATE())
                """).update();
        controller.recover();
        assertThat(executions.getExecution(42).execution().currentAttempt()).isEqualTo(2);
        assertThat(executions.getExecution(43).execution().currentAttempt()).isEqualTo(2);
    }
}
