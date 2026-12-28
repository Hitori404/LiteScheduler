package com.xq.litescheduler.executor;

import com.rabbitmq.client.Channel;
import com.xq.litescheduler.api.ExecutionApi;
import com.xq.litescheduler.controller.RecoveryCandidate;
import com.xq.litescheduler.controller.RecoveryTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.messaging.AttemptOutbox;
import com.xq.litescheduler.messaging.ClaimedMessage;
import com.xq.litescheduler.messaging.RabbitMessageSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 通过独立 MySQL 库验证执行器和恢复控制器共享的执行及尝试记录。 */
@SpringBootTest(classes = ExecutionTransactionTests.ExecutorConfiguration.class,
        properties = {"litescheduler.executor.retry-base-seconds=10", "litescheduler.executor.lease-seconds=6",
                "litescheduler.dispatch.queue=executor-test-${random.uuid}",
                "spring.rabbitmq.listener.simple.auto-startup=false", "console.token=executor-test"})
@EnabledIfSystemProperty(named = "executor.test.mysql", matches = "true")
class ExecutionTransactionTests {

    /** 装配执行器和队列，监听容器由 RabbitMQ 用例手动启停。 */
    @EnableAutoConfiguration
    @Import({ExecutionTransaction.class, RabbitExecutionConsumer.class, RabbitMessageSender.class,
            ExecutionApi.class, RecoveryTransaction.class, AttemptOutbox.class})
    static class ExecutorConfiguration {
    }

    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private ExecutionTransaction transaction;
    @MockitoBean
    private ClusterLeases leases;
    @MockitoSpyBean
    private DataSource dataSource;
    private final ExecutionMessage message = new ExecutionMessage(701, 42, 1);
    private boolean inserted;

    /** 在空库准备已发布但尚未写回 SENT 的执行快照。无入参，无返回值。 */
    @BeforeEach
    void PrepareExecution() {
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_execution").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox").query(Long.class).single()).isZero();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_attempt").query(Long.class).single()).isZero();
        jdbcClient.sql("""
                INSERT INTO job_execution (execution_id, job_id, job_name, scheduled_time, status, current_attempt, created_at)
                VALUES (42, 17, '每分钟打印', '2026-12-15 02:00:00', 'WAITING', 1, UTC_TIMESTAMP(6))
                """).update();
        inserted = true;
        jdbcClient.sql("""
                INSERT INTO job_outbox (message_id, execution_id, attempt_no, status, created_at)
                VALUES (701, 42, 1, 'CLAIMED', UTC_TIMESTAMP(6))
                """).update();
    }

    /** 仅清理本测试创建的执行及其消息和尝试。无入参，无返回值。 */
    @AfterEach
    void RemoveExecution() {
        if (inserted) {
            jdbcClient.sql("DELETE FROM job_attempt WHERE execution_id = 42").update();
            jdbcClient.sql("DELETE FROM job_outbox WHERE execution_id = 42").update();
            jdbcClient.sql("DELETE FROM job_execution WHERE execution_id = 42").update();
        }
    }

    @Test
    void unpreparedNodeDefersTheSameMessageAndLegacyClaimCannotSimulateAProgram() {
        jdbcClient.sql("""
                UPDATE job_execution SET resource_id=7, program_arguments=JSON_ARRAY('日报'),
                    timeout_seconds=2, max_attempts=1 WHERE execution_id=42
                """).update();
        assertThat(transaction.Claim(message, UUID.randomUUID())).isEmpty();
        assertThat(ReadExecutionStatus()).isEqualTo("WAITING");
        assertThat(transaction.AttemptExists(message)).isFalse();
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM job_outbox WHERE message_id=701 AND status='PENDING'
                AND attempt_no=1 AND next_send_at IS NOT NULL
                """).query(Long.class).single()).isOne();
        // 旧消费者仍可能持有旧连接。复现旧版的领取语句，避免一次程序执行被误报成模拟成功。
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbcClient.sql("""
                UPDATE job_execution SET status='RUNNING'
                WHERE execution_id=42 AND status='WAITING' AND current_attempt=1
                """).update()).hasMessageContaining("chk_program_claim");
        assertThat(ReadExecutionStatus()).isEqualTo("WAITING");
    }

    @Test
    void snapshotControlsBothLeaseDeadlineAndMaximumAttempts() {
        jdbcClient.sql("""
                UPDATE job_execution SET resource_id=7, program_arguments=JSON_ARRAY('月 报'),
                       timeout_seconds=3, max_attempts=1 WHERE execution_id=42
                """).update();
        var original = transaction.Claim(message, UUID.randomUUID(), () -> true).orElseThrow();
        assertThat(original.resourceId()).isEqualTo(7);
        assertThat(original.programArguments()).contains("月 报");
        assertThat(transaction.Renew(message)).isTrue();
        assertThat(transaction.RemainingLeaseMicros(message)).isBetween(1L, 3_000_000L);
        assertThat(transaction.Finish(message, new IllegalStateException("临时取件失败"))).isTrue();
        assertThat(ReadExecutionStatus()).isEqualTo("FAILED");
    }

    @Test
    void storeActualExitCodeOnlyUnderTheCurrentLease() {
        jdbcClient.sql("""
                UPDATE job_execution SET resource_id=8, program_arguments=JSON_ARRAY(),
                       timeout_seconds=30, max_attempts=2 WHERE execution_id=42
                """).update();
        transaction.Claim(message, UUID.randomUUID(), () -> true).orElseThrow();
        assertThat(transaction.Finish(message, null)).isFalse();
        assertThat(ReadExecutionStatus()).isEqualTo("RUNNING");
        var report = new ProgramResult(19, 1_799_999_999_000_000L, 1_799_999_999_125_000L);
        assertThat(transaction.finishProgram(message, report)).isTrue();
        assertThat(transaction.finishProgram(message, new ProgramResult(0, 1, 2))).isFalse();
        assertThat(ReadExecutionStatus()).isEqualTo("RETRY_WAIT");
        assertThat(jdbcClient.sql("""
                SELECT exit_code=19 AND TIMESTAMPDIFF(MICROSECOND,started_at,ended_at)=125000
                       AND result='FAILED' AND error_message LIKE '%19%' FROM job_attempt WHERE execution_id=42
                """).query(Boolean.class).single()).isTrue();
    }

    /** 错误编号必须明确拒绝，不能误认成重复消息。无入参，无返回值。 */
    @Test
    void RejectMismatchedOutboxNumbersWithoutTakingTheExecution() {
        ExecutionMessage[] invalid = {new ExecutionMessage(702, 42, 1), new ExecutionMessage(701, 42, 2),
                new ExecutionMessage(701, 43, 1)};
        // 分别替换三个编号，确认每次拒绝都保留原尝试。
        for (ExecutionMessage candidate : invalid) {
            try {
                transaction.Claim(candidate, UUID.randomUUID());
                fail("应拒绝编号不匹配的消息 " + candidate);
            } catch (InvalidExecutionMessageException expected) {
                assertThat(expected).hasMessageContaining("job_outbox");
            }
        }
        assertThat(transaction.Claim(message, UUID.randomUUID())).isPresent();
    }

    /** 分发写回前即可领取一次，重投不能重新开始同一次尝试。无入参，无返回值。 */
    @Test
    void ClaimSnapshotOnlyOnceBeforePublisherMarksSent() {
        assertThat(transaction.Claim(message, UUID.randomUUID())).contains(
                new JobExecution(17, "每分钟打印", Instant.parse("2026-12-15T02:00:00Z")));
        assertThat(transaction.Claim(message, UUID.randomUUID())).isEmpty();
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM job_execution e JOIN job_attempt a ON e.execution_id = a.execution_id
                WHERE e.status = 'RUNNING' AND a.attempt_no = e.current_attempt AND a.executor_id IS NOT NULL
                  AND a.claimed_at < a.lease_until AND a.lease_until <= a.max_run_until AND a.finished_at IS NULL
                """).query(Long.class).single()).isOne();
    }

    /** 续租在最长运行截止处封顶，过期后不能再续。无入参，无返回值。 */
    @Test
    void RenewalStopsAtMaximumRunTimeAndCannotReviveAnExpiredLease() {
        transaction.Claim(message, UUID.randomUUID());
        jdbcClient.sql("""
                UPDATE job_attempt SET lease_until = UTC_TIMESTAMP(6) + INTERVAL 3 SECOND,
                                       max_run_until = UTC_TIMESTAMP(6) + INTERVAL 5 SECOND
                WHERE execution_id = 42
                """).update();
        assertThat(transaction.Renew(message)).isTrue();
        assertThat(jdbcClient.sql("SELECT lease_until = max_run_until FROM job_attempt")
                .query(Boolean.class).single()).isTrue();
        assertThat(transaction.Renew(message)).isTrue();
        jdbcClient.sql("UPDATE job_attempt SET lease_until = UTC_TIMESTAMP(6) WHERE execution_id = 42").update();
        assertThat(transaction.Renew(message)).isFalse();
        assertThat(transaction.Finish(message, null)).isFalse();
    }

    /** 仅持有租约的实例可以写回一次结果，结束后不能续租或重复写回。无入参，无返回值。 */
    @Test
    void OnlyTheCurrentOwnerCanFinishOnce() {
        transaction.Claim(message, UUID.randomUUID());
        String owner = jdbcClient.sql("SELECT executor_id FROM job_attempt").query(String.class).single();
        jdbcClient.sql("UPDATE job_attempt SET executor_id = 'other' WHERE execution_id = 42").update();
        assertThat(transaction.Renew(message)).isFalse();
        assertThat(transaction.Finish(message, null)).isFalse();
        assertThat(transaction.IsActive(message)).isFalse();
        assertThat(ReadExecutionStatus()).isEqualTo("RUNNING");
        jdbcClient.sql("UPDATE job_attempt SET executor_id = ? WHERE execution_id = 42").param(owner).update();
        assertThat(transaction.Finish(message, null)).isTrue();
        assertThat(transaction.Finish(message, new RuntimeException("迟到的失败"))).isFalse();
        assertThat(transaction.Renew(message)).isFalse();
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM job_execution e JOIN job_attempt a ON e.execution_id = a.execution_id
                WHERE e.status = 'SUCCESS' AND a.result = 'SUCCESS' AND a.finished_at IS NOT NULL
                  AND e.next_retry_time IS NULL AND a.error_message IS NULL
                """).query(Long.class).single()).isOne();
    }

    /**
     * 失败只登记重试时间，第三次或参数错误直接结束。无返回值。
     *
     * @param attemptNo 当前尝试编号
     * @param permanent 是否为明确不可重试的错误
     * @param expectedSeconds 预期基础等待秒数，0 表示不再重试
     */
    @ParameterizedTest
    @CsvSource({"1,false,10", "2,false,20", "3,false,0", "1,true,0"})
    void RecordFailureWithoutCreatingAnotherAttempt(int attemptNo, boolean permanent, int expectedSeconds) {
        jdbcClient.sql("UPDATE job_execution SET current_attempt = ? WHERE execution_id = 42").param(attemptNo).update();
        jdbcClient.sql("UPDATE job_outbox SET attempt_no = ? WHERE message_id = 701").param(attemptNo).update();
        ExecutionMessage current = new ExecutionMessage(701, 42, attemptNo);
        transaction.Claim(current, UUID.randomUUID());
        RuntimeException failure = new RuntimeException("打印失败");
        if (permanent) {
            failure = new IllegalArgumentException("打印失败");
        }
        assertThat(transaction.Finish(current, failure)).isTrue();
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM job_attempt WHERE result = 'FAILED' AND finished_at IS NOT NULL
                  AND error_message LIKE '%打印失败' AND attempt_no = ?
                """).param(attemptNo).query(Long.class).single()).isOne();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox").query(Long.class).single()).isOne();
        if (expectedSeconds == 0) {
            assertThat(jdbcClient.sql("""
                    SELECT status = 'FAILED' AND next_retry_time IS NULL FROM job_execution
                    """).query(Boolean.class).single()).isTrue();
        } else {
            long delay = jdbcClient.sql("""
                    SELECT TIMESTAMPDIFF(MICROSECOND, a.finished_at, e.next_retry_time)
                    FROM job_execution e JOIN job_attempt a ON e.execution_id = a.execution_id
                    WHERE e.status = 'RETRY_WAIT' AND e.current_attempt = a.attempt_no
                    """).query(Long.class).single();
            assertThat(delay).isBetween(expectedSeconds * 1_000_000L + 1000, expectedSeconds * 1_000_000L + 500_000);
        }
    }

    /** 收到原消息、重投和错号时只打印一次。入参为本次捕获的日志，无返回值。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void AcknowledgeSuccessAndDuplicateButRejectMismatch(CapturedOutput output) throws Exception {
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction);
        Channel channel = mock(Channel.class);
        consumer.onMessage(Delivery(1, 701), channel);
        assertThat(ReadExecutionStatus()).isEqualTo("SUCCESS");
        consumer.onMessage(Delivery(2, 701), channel);
        consumer.onMessage(Delivery(3, 702), channel);
        verify(channel).basicAck(1, false);
        verify(channel).basicAck(2, false);
        verify(channel).basicReject(3, false);
        verifyNoMoreInteractions(channel);
        assertThat(output.getAll()).containsOnlyOnce(
                "executionId=42 attemptNo=1 jobId=17 jobName=每分钟打印 scheduledTime=2026-12-15T02:00:00Z");
    }

    /** 根据投递标签和消息编号构造执行 42 的第一轮投递，返回 RabbitMQ 消息。 */
    private Message Delivery(long tag, long messageId) {
        String body = "{\"messageId\":" + messageId + ",\"executionId\":42,\"attemptNo\":1}";
        Message delivery = new Message(body.getBytes(StandardCharsets.UTF_8));
        delivery.getMessageProperties().setDeliveryTag(tag);
        return delivery;
    }

    /** 慢业务运行时独立续租，失效后中断业务并跳过迟到结果。无入参，无返回值。 */
    @Test
    void RenewDuringWorkAndInterruptOnLeaseLoss() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction) {
            /** 模拟运行中的业务，入参为消息和执行快照，无返回值。 */
            @Override
            protected void Print(ExecutionMessage message, JobExecution jobExecution) {
                try {
                    // 等待首次续租后模拟租约失效，最长等待五秒。
                    for (int check = 0; check < 50; check++) {
                        if (jdbcClient.sql("""
                                SELECT lease_until > claimed_at + INTERVAL 6 SECOND FROM job_attempt
                                """).query(Boolean.class).single()) {
                            jdbcClient.sql("UPDATE job_attempt SET lease_until = UTC_TIMESTAMP(6) WHERE execution_id = 42")
                                    .update();
                            Thread.sleep(5000);
                            return;
                        }
                        Thread.sleep(100);
                    }
                } catch (InterruptedException exception) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
        };
        Channel channel = mock(Channel.class);
        consumer.onMessage(Delivery(1, 701), channel);
        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(ReadExecutionStatus()).isEqualTo("RUNNING");
        assertThat(transaction.IsActive(message)).isFalse();
        verify(channel).basicAck(1, false);
    }

    /** 领取前和业务完成后分别断开一次数据库连接，恢复后仅打印一次。入参为日志，无返回值。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void DatabaseOutagesDoNotRejectTheDeliveryOrReplayBusiness(CapturedOutput output) throws Exception {
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction) {
            /** 完成正常打印后模拟写回前断连，入参为消息和快照，无返回值。 */
            @Override
            protected void Print(ExecutionMessage message, JobExecution jobExecution) {
                super.Print(message, jobExecution);
                try {
                    doThrow(new SQLException("写回连接中断")).doCallRealMethod().when(dataSource).getConnection();
                } catch (SQLException exception) {
                    throw new IllegalStateException(exception);
                }
            }
        };
        Channel channel = mock(Channel.class);
        when(channel.isOpen()).thenReturn(true);
        doThrow(new SQLException("领取连接中断")).doCallRealMethod().when(dataSource).getConnection();
        consumer.onMessage(Delivery(1, 701), channel);
        verify(channel, never()).basicReject(1, false);
        verify(channel).basicAck(1, false);
        assertThat(ReadExecutionStatus()).isEqualTo("SUCCESS");
        assertThat(output.getAll()).containsOnlyOnce("executionId=42 attemptNo=1 jobId=17");
    }

    /**
     * 向独立队列连续发布原消息和重投，消费者停止后队列无待确认消息。无返回值。
     *
     * @param sender 项目发送端
     * @param admin 测试队列管理器
     * @param queue 本次测试独立队列
     * @param container 执行器监听容器
     * @param template 检查队列剩余消息的客户端
     * @param output 捕获的业务日志
     */
    @Test
    @EnabledIfSystemProperty(named = "executor.test.rabbit", matches = "true")
    @ExtendWith(OutputCaptureExtension.class)
    void ConsumeDuplicateDeliveriesFromSharedQueue(@Autowired RabbitMessageSender sender, @Autowired AmqpAdmin admin,
                                                  @Autowired Queue queue, @Autowired SimpleMessageListenerContainer container,
                                                  @Autowired RabbitTemplate template, CapturedOutput output) throws Exception {
        admin.declareQueue(queue);
        try {
            ClaimedMessage outgoing = new ClaimedMessage(701, 42, 1, 0, "token");
            assertThat(sender.Publish(outgoing)).isEmpty();
            assertThat(sender.Publish(outgoing)).isEmpty();
            container.start();
            // 等待两次投递出队和结果落库，最多轮询十秒。
            for (int check = 0; check < 100; check++) {
                if (admin.getQueueInfo(queue.getName()).getMessageCount() == 0
                        && "SUCCESS".equals(ReadExecutionStatus())) {
                    break;
                }
                Thread.sleep(100);
            }
            container.stop();
            assertThat(ReadExecutionStatus()).isEqualTo("SUCCESS");
            assertThat(template.receive(queue.getName(), 500)).isNull();
            assertThat(output.getAll()).containsOnlyOnce("executionId=42 attemptNo=1 jobId=17");
        } finally {
            container.stop();
            admin.deleteQueue(queue.getName());
        }
    }

    /** 无论模拟还是程序执行，两个事务同时领取同一条消息时只有一方可以执行业务。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ConcurrentClaimsHaveOneWinner(boolean program) throws Exception {
        if (program) {
            jdbcClient.sql("""
                    UPDATE job_execution SET resource_id=8, program_arguments=JSON_ARRAY(),
                        timeout_seconds=30, max_attempts=1 WHERE execution_id=42
                    """).update();
        }
        CountDownLatch ready = new CountDownLatch(2);
        Callable<Optional<JobExecution>> claimant = new Callable<>() {
            /** 等待另一个领取方就绪后竞争，返回领取结果。无入参。 */
            @Override
            public Optional<JobExecution> call() throws InterruptedException {
                ready.countDown();
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                return transaction.Claim(message, UUID.randomUUID(), () -> program);
            }
        };
        try (var workers = Executors.newFixedThreadPool(2)) {
            Future<Optional<JobExecution>> first = workers.submit(claimant);
            Future<Optional<JobExecution>> second = workers.submit(claimant);
            assertThat(first.get().isPresent()).isNotEqualTo(second.get().isPresent());
        }
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_attempt").query(Long.class).single()).isOne();
    }

    /** 仅替代分片授权，取消、领取、恢复和待发消息都使用独立的真实 MySQL 事务。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelProgramWhileClaimingOrRecovering(boolean retry, @Autowired ExecutionApi api,
                                                @Autowired RecoveryTransaction recovery) throws Exception {
        jdbcClient.sql("""
                UPDATE job_execution SET resource_id=8, program_arguments=JSON_ARRAY(), shard_id=3,
                    timeout_seconds=30, max_attempts=2 WHERE execution_id=42
                """).update();
        var shard = new ShardLease(3, 11, "test");
        when(leases.LockValid(shard)).thenReturn(true);
        if (retry) {
            transaction.Claim(message, UUID.randomUUID(), () -> true).orElseThrow();
            transaction.finishProgram(message, new ProgramResult(19, 1, 2));
            api.RetryNow(42, "executor-test", new ObjectMapper().readTree("{\"expectedAttempt\":1}"));
        }
        var candidate = new RecoveryCandidate(42, 1, api.Get(42).execution().nextRetryTime());
        var ready = new CountDownLatch(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var competing = workers.submit(() -> {
                ready.countDown();
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                return retry ? recovery.Retry(shard, candidate)
                        : transaction.Claim(message, UUID.randomUUID(), () -> true).isPresent();
            });
            ready.countDown();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            try {
                assertThat(api.Cancel(42, "executor-test").status()).isEqualTo("CANCELLED");
            } catch (ResponseStatusException conflict) {
                assertThat(conflict.getStatusCode().value()).isEqualTo(409);
                assertThat(retry).isFalse();
                assertThat(competing.get()).isTrue();
                assertThat(ReadExecutionStatus()).isEqualTo("RUNNING");
                return;
            }
            boolean advanced = competing.get();
            if (!retry) assertThat(advanced).isFalse();
            assertThat(recovery.Retry(shard, candidate)).isFalse();
            var messages = jdbcClient.sql("""
                    SELECT message_id, execution_id, attempt_no FROM job_outbox WHERE execution_id=42
                    """).query(ExecutionMessage.class).list();
            assertThat(messages).hasSize(advanced ? 2 : 1);
            for (var delivery : messages) {
                assertThat(transaction.Claim(delivery, UUID.randomUUID(), () -> true)).isEmpty();
            }
            assertThat(ReadExecutionStatus()).isEqualTo("CANCELLED");
            assertThat(api.Get(42).attempts()).hasSize(retry ? 1 : 0);
        }
    }

    /** 尝试插入冲突时，领取事务必须撤销 RUNNING。无入参，无返回值。 */
    @Test
    void FailedAttemptInsertRollsBackTheClaim() throws Exception {
        transaction.Claim(message, UUID.randomUUID());
        jdbcClient.sql("UPDATE job_execution SET status = 'WAITING' WHERE execution_id = 42").update();
        try {
            transaction.Claim(message, UUID.randomUUID());
            fail("同一尝试不能插入两次");
        } catch (DuplicateKeyException expected) {
            assertThat(ReadExecutionStatus()).isEqualTo("WAITING");
        }
        Channel channel = mock(Channel.class);
        new RabbitExecutionConsumer(new ObjectMapper(), transaction).onMessage(Delivery(1, 701), channel);
        verify(channel).basicAck(1, false);
        assertThat(ReadExecutionStatus()).isEqualTo("WAITING");
    }

    /** 当前尝试已变化时，旧投递不能打印或续租，迟到的结果不能覆盖新尝试。无入参，无返回值。 */
    @Test
    void LateResultCannotChangeANewerAttempt() throws Exception {
        transaction.Claim(message, UUID.randomUUID());
        jdbcClient.sql("UPDATE job_execution SET current_attempt = 2 WHERE execution_id = 42").update();
        assertThat(transaction.Renew(message)).isFalse();
        assertThat(transaction.Finish(message, null)).isFalse();
        Channel channel = mock(Channel.class);
        new RabbitExecutionConsumer(new ObjectMapper(), transaction).onMessage(Delivery(1, 701), channel);
        verify(channel).basicAck(1, false);
        assertThat(ReadExecutionStatus()).isEqualTo("RUNNING");
    }

    /** 业务异常在提交失败记录后确认，保留当前尝试编号。无入参，无返回值。 */
    @Test
    void PrintFailureIsRecordedBeforeAcknowledgement() throws Exception {
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction) {
            /** 模拟接收消息和快照后打印失败，无返回值。 */
            @Override
            protected void Print(ExecutionMessage message, JobExecution jobExecution) {
                throw new RuntimeException("打印组件暂不可用");
            }
        };
        Channel channel = mock(Channel.class);
        doAnswer(new Answer<Void>() {
            /** 在真实确认时点用另一条连接检查已提交结果，入参为通道调用，无返回值。 */
            @Override
            public Void answer(InvocationOnMock invocation) throws SQLException {
                try (Connection connection = dataSource.getConnection();
                     Statement statement = connection.createStatement();
                     ResultSet result = statement.executeQuery("""
                             SELECT e.status, e.current_attempt, a.error_message
                             FROM job_execution e JOIN job_attempt a ON e.execution_id = a.execution_id
                             WHERE e.execution_id = 42
                             """)) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getString("status")).isEqualTo("RETRY_WAIT");
                    assertThat(result.getInt("current_attempt")).isOne();
                    assertThat(result.getString("error_message")).endsWith("打印组件暂不可用");
                }
                return null;
            }
        }).when(channel).basicAck(1, false);
        consumer.onMessage(Delivery(1, 701), channel);
        verify(channel).basicAck(1, false);
    }

    /** 续租瞬断后剩余租期不足一个周期，数据库恢复就必须续租。无入参，无返回值。 */
    @Test
    void RenewImmediatelyAfterDatabaseRecovery() throws Exception {
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction) {
            /** 缩短首个租约并模拟首次续租失败，入参为本轮消息和快照，无返回值。 */
            @Override
            protected void Print(ExecutionMessage message, JobExecution jobExecution) {
                jdbcClient.sql("""
                        UPDATE job_attempt SET lease_until = UTC_TIMESTAMP(6) + INTERVAL 4500000 MICROSECOND
                        WHERE execution_id = 42
                        """).update();
                try {
                    doThrow(new SQLException("续租连接中断")).doCallRealMethod().when(dataSource).getConnection();
                    Thread.sleep(5200);
                } catch (SQLException exception) {
                    throw new IllegalStateException(exception);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        Channel channel = mock(Channel.class);
        when(channel.isOpen()).thenReturn(true);
        consumer.onMessage(Delivery(1, 701), channel);
        assertThat(ReadExecutionStatus()).isEqualTo("SUCCESS");
        verify(channel).basicAck(1, false);
    }

    /** 领取事务已提交但响应丢失时，本次投递继续执行，后续重投跳过。入参为日志，无返回值。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void RecoverCommittedClaimWithoutRunningRedelivery(CapturedOutput output) throws Exception {
        Connection connection = spy(dataSource.getConnection());
        doAnswer(new Answer<Void>() {
            /** 先执行真实 JDBC 提交再模拟响应丢失，入参是提交调用，无返回值。 */
            @Override
            public Void answer(InvocationOnMock invocation) throws Throwable {
                invocation.callRealMethod();
                throw new SQLException("提交响应丢失");
            }
        }).when(connection).commit();
        doReturn(connection).doCallRealMethod().when(dataSource).getConnection();
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction);
        Channel channel = mock(Channel.class);
        when(channel.isOpen()).thenReturn(true);
        consumer.onMessage(Delivery(1, 701), channel);
        consumer.onMessage(Delivery(2, 701), channel);
        verify(channel).basicAck(1, false);
        verify(channel).basicAck(2, false);
        assertThat(ReadExecutionStatus()).isEqualTo("SUCCESS");
        assertThat(output.getAll()).containsOnlyOnce("executionId=42 attemptNo=1 jobId=17");
    }

    /** 读取测试准备的执行 42，返回当前状态。无入参。 */
    private String ReadExecutionStatus() {
        return jdbcClient.sql("SELECT status FROM job_execution WHERE execution_id = 42").query(String.class).single();
    }

    /** 续租请求阻塞超过已知租期时仍要中断业务，数据库恢复后才能确认。无入参，无返回值。 */
    @Test
    void InterruptWorkAtLeaseDeadlineEvenWhenDatabaseIsBlocked() throws Exception {
        CountDownLatch interrupted = new CountDownLatch(1);
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction) {
            /** 模拟慢业务和阻塞的数据库连接，入参为消息和快照，无返回值。 */
            @Override
            protected void Print(ExecutionMessage message, JobExecution jobExecution) {
                try {
                    doAnswer(new Answer<Connection>() {
                        /** 将第一次续租连接延迟到租约过期，入参为 JDBC 调用，返回真实连接。 */
                        @Override
                        public Connection answer(InvocationOnMock invocation) throws Throwable {
                            Thread.sleep(6000);
                            return (Connection) invocation.callRealMethod();
                        }
                    }).doCallRealMethod().when(dataSource).getConnection();
                    Thread.sleep(7200);
                } catch (SQLException exception) {
                    throw new IllegalStateException(exception);
                } catch (InterruptedException exception) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
            }
        };
        Channel channel = mock(Channel.class);
        consumer.onMessage(Delivery(1, 701), channel);
        assertThat(interrupted.getCount()).isZero();
        assertThat(ReadExecutionStatus()).isEqualTo("RUNNING");
        verify(channel).basicAck(1, false);
    }
}
