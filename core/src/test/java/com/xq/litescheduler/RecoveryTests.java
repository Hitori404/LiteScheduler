package com.xq.litescheduler;

import com.xq.litescheduler.controller.RecoveryController;
import com.xq.litescheduler.api.ExecutionApi;
import com.xq.litescheduler.controller.RecoveryCandidate;
import com.xq.litescheduler.controller.RecoveryTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.executor.ExecutionMessage;
import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterCoordinator;
import org.junit.jupiter.api.BeforeEach;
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

    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private ClusterCoordinator coordinator;
    @Autowired
    private RecoveryController controller;
    @Autowired
    private ExecutionTransaction executor;
    @Autowired
    private RecoveryTransaction recovery;
    @Autowired
    private ClusterLeases leases;
    @Autowired
    private ExecutionApi executionApi;
    private final ExecutionMessage message = new ExecutionMessage(701, 42, 1);

    /** 在独立空库中为分片 3 准备一条已发布的执行，数据随用例回滚。 */
    @BeforeEach
    void Prepare() {
        coordinator.Heartbeat();
        coordinator.Distribute();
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
    void ExpireOnlyTheCurrentUnfinishedAttempt() {
        assertThat(executor.Claim(message, UUID.randomUUID())).isPresent();
        assertThat(executor.Renew(message)).isTrue();
        controller.Recover();
        assertThat(executor.IsActive(message)).isTrue();
        jdbcClient.sql("UPDATE job_attempt SET lease_until = UTC_TIMESTAMP(6) WHERE execution_id = 42").update();
        controller.Recover();
        assertThat(executor.Finish(message, null)).isFalse();
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM job_execution e JOIN job_attempt a ON e.execution_id = a.execution_id
                WHERE e.execution_id = 42 AND e.status = 'RETRY_WAIT' AND e.current_attempt = 1
                  AND a.result = 'FAILED' AND a.error_message LIKE '%超时%'
                  AND TIMESTAMPDIFF(MICROSECOND, a.finished_at, e.next_retry_time) BETWEEN 5001000 AND 5500000
                """).query(Integer.class).single()).isOne();
    }

    /** 业务失败后到期再发新消息，第三次超时直接失败，不能继续生成第四条消息。 */
    @Test
    void RetryTheSameExecutionAtMostTwice() {
        ExecutionMessage current = message;
        // 第一次和第二次领取后模拟临时故障，分别使对应的重试时间到期。
        for (int attemptNo = 1; attemptNo <= 2; attemptNo++) {
            assertThat(executor.Claim(current, UUID.randomUUID())).isPresent();
            assertThat(executor.Finish(current, new RuntimeException("临时故障"))).isTrue();
            controller.Recover();
            assertThat(Status()).isEqualTo("RETRY_WAIT");
            jdbcClient.sql("UPDATE job_execution SET next_retry_time = UTC_TIMESTAMP(6) WHERE execution_id = 42").update();
            controller.Recover();
            controller.Recover();
            assertThat(Status()).isEqualTo("WAITING");
            assertThat(executor.Claim(current, UUID.randomUUID())).isEmpty();
            current = jdbcClient.sql("""
                    SELECT message_id, execution_id, attempt_no FROM job_outbox
                    WHERE execution_id = 42 AND attempt_no = ? AND status = 'PENDING' AND failure_count = 0
                    """).param(attemptNo + 1).query(ExecutionMessage.class).single();
            assertThat(current.messageId()).isNotEqualTo(message.messageId());
        }
        assertThat(executor.Claim(current, UUID.randomUUID())).isPresent();
        jdbcClient.sql("UPDATE job_attempt SET lease_until = UTC_TIMESTAMP(6) WHERE execution_id = 42 AND attempt_no = 3")
                .update();
        controller.Recover();
        assertThat(Status()).isEqualTo("FAILED");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox WHERE execution_id = 42")
                .query(Integer.class).single()).isEqualTo(3);
    }

    /** 返回本例执行的当前状态。 */
    private String Status() {
        return jdbcClient.sql("SELECT status FROM job_execution WHERE execution_id = 42").query(String.class).single();
    }

    /** 从捕获的日志 output 确认不同页都能告警，排队不会消耗业务尝试次数。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void ReportQueueProblemsWithoutRetrying(CapturedOutput output) {
        jdbcClient.sql("UPDATE job_outbox SET sent_at = UTC_TIMESTAMP() - INTERVAL 1 DAY WHERE message_id = 701")
                .update();
        jdbcClient.sql("""
                INSERT INTO job_execution (execution_id, job_id, job_name, scheduled_time, status,
                                           current_attempt, shard_id, created_at)
                VALUES (43, 2, '缺消息', UTC_DATE(), 'WAITING', 1, 3, UTC_TIMESTAMP())
                """).update();
        controller.CheckWaiting();
        assertThat(output.getOut()).contains("长时间未领取，executionId=42", "缺少待发消息，executionId=43");
        assertThat(Status()).isEqualTo("WAITING");
        assertThat(jdbcClient.sql("SELECT current_attempt FROM job_execution WHERE execution_id = 42")
                .query(Integer.class).single()).isOne();
    }

    /** 重试和取消都必须重新检查数据库中的当前状态，失效任期不得提交。 */
    @Test
    void FenceStaleRecoveryAndRespectCancellation() {
        assertThat(executor.Claim(message, UUID.randomUUID())).isPresent();
        assertThat(executor.Finish(message, new RuntimeException("临时故障"))).isTrue();
        jdbcClient.sql("UPDATE job_execution SET next_retry_time = UTC_TIMESTAMP(6) WHERE execution_id = 42").update();
        ShardLease stale = leases.Owned().get(3);
        RecoveryCandidate candidate = new RecoveryCandidate(42, 1, executionApi.Get(42).execution().nextRetryTime());
        jdbcClient.sql("UPDATE scheduler_shard SET epoch = epoch + 1 WHERE shard_id = 3").update();
        assertThat(recovery.Retry(stale, candidate)).isFalse();
        assertThat(executionApi.Cancel(42).status()).isEqualTo("CANCELLED");
        assertThat(recovery.Retry(leases.Owned().get(3), candidate)).isFalse();
        assertThat(executor.Claim(message, UUID.randomUUID())).isEmpty();
        assertThat(executionApi.Get(42).attempts()).hasSize(1);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox WHERE execution_id = 42")
                .query(Integer.class).single()).isOne();
    }

    /** 候选扫描后，尝试号、允许重试时间或剩余机会发生变化都不能安排新消息。 */
    @Test
    void RecheckAttemptAndDeadlineBeforeRetrying() {
        ShardLease shard = leases.Owned().get(3);
        jdbcClient.sql("""
                UPDATE job_execution SET status = 'RETRY_WAIT', current_attempt = 2, next_retry_time = UTC_DATE()
                WHERE execution_id = 42
                """).update();
        LocalDateTime due = executionApi.Get(42).execution().nextRetryTime();
        assertThat(recovery.Retry(shard, new RecoveryCandidate(42, 1, due))).isFalse();
        jdbcClient.sql("""
                UPDATE job_execution SET next_retry_time = UTC_TIMESTAMP(6) + INTERVAL 1 DAY WHERE execution_id = 42
                """).update();
        assertThat(recovery.Retry(shard, new RecoveryCandidate(42, 2, due))).isFalse();
        jdbcClient.sql("""
                UPDATE job_execution SET current_attempt = 3, next_retry_time = UTC_DATE() WHERE execution_id = 42
                """).update();
        assertThat(recovery.Retry(shard, new RecoveryCandidate(42, 3, due))).isFalse();
        assertThat(Status()).isEqualTo("RETRY_WAIT");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox WHERE execution_id = 42")
                .query(Integer.class).single()).isOne();
    }

    /** 独立连接占用一条执行时，恢复事务跳过它，同分片的其他执行仍可重试。 */
    @Test
    void SkipLockedExecutionAndRetryAnother(@Autowired DataSource dataSource) throws SQLException {
        ShardLease shard = leases.Owned().get(3);
        jdbcClient.sql("""
                UPDATE job_execution SET status = 'RETRY_WAIT', next_retry_time = UTC_DATE() WHERE execution_id = 42
                """).update();
        LocalDateTime due = executionApi.Get(42).execution().nextRetryTime();
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement("""
                    INSERT INTO job_execution (execution_id, job_id, job_name, scheduled_time, status,
                                               current_attempt, shard_id, created_at, next_retry_time)
                    VALUES (43, 2, '占用中', UTC_DATE(), 'RETRY_WAIT', 1, 3, UTC_TIMESTAMP(), UTC_DATE())
                    """)) {
                statement.executeUpdate();
                assertThat(recovery.Retry(shard, new RecoveryCandidate(43, 1, due))).isFalse();
                assertThat(recovery.Retry(shard, new RecoveryCandidate(42, 1, due))).isTrue();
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
    void CancelBeforeClaimPreservesTheOriginalMessage() {
        assertThat(executionApi.Cancel(42).status()).isEqualTo("CANCELLED");
        assertThat(executor.Claim(message, UUID.randomUUID())).isEmpty();
        assertThat(executionApi.Get(42).attempts()).isEmpty();
    }

    /** 分页上限为一，同一秒到期的两条记录都要得到本轮检查。 */
    @Test
    void VisitEveryRetryPageWithTiedDeadlines() {
        jdbcClient.sql("""
                UPDATE job_execution SET status = 'RETRY_WAIT', next_retry_time = UTC_DATE()
                WHERE execution_id = 42
                """).update();
        jdbcClient.sql("""
                INSERT INTO job_execution (execution_id, job_id, job_name, scheduled_time, status,
                                           current_attempt, shard_id, created_at, next_retry_time)
                VALUES (43, 2, '第二页', UTC_DATE(), 'RETRY_WAIT', 1, 3, UTC_TIMESTAMP(), UTC_DATE())
                """).update();
        controller.Recover();
        assertThat(executionApi.Get(42).execution().currentAttempt()).isEqualTo(2);
        assertThat(executionApi.Get(43).execution().currentAttempt()).isEqualTo(2);
    }
}
