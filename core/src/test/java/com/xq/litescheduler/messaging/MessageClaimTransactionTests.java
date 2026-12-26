package com.xq.litescheduler.messaging;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 在单独准备的空 MySQL 库中验证领取、接管和结果回写。
 */
@SpringBootTest(classes = MessageClaimTransactionTests.DatabaseConfiguration.class,
        properties = "litescheduler.dispatch.queue=dispatch-test-${random.uuid}")
@EnabledIfSystemProperty(named = "dispatch.test.mysql", matches = "true")
class MessageClaimTransactionTests {

    /** 装配分发组件，由测试手动触发每轮领取。 */
    @EnableAutoConfiguration
    @Import({MessageClaimTransaction.class, RabbitMessageSender.class, MessageDispatcher.class})
    static class DatabaseConfiguration {
    }

    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private MessageClaimTransaction transaction;
    @Autowired
    private DataSource dataSource;
    private boolean inserted;

    /** 确认待发消息表为空后插入一条首次尝试。无入参，无返回值。 */
    @BeforeEach
    void PrepareMessage() {
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox").query(Long.class).single()).isZero();
        jdbcClient.sql("""
                INSERT INTO job_outbox (message_id, execution_id, attempt_no, status, created_at)
                VALUES (701, 42, 1, 'PENDING', UTC_TIMESTAMP(6))
                """).update();
        inserted = true;
    }

    /** 仅清理本用例插入的记录。无入参，无返回值。 */
    @AfterEach
    void RemoveMessage() {
        if (inserted) {
            jdbcClient.sql("DELETE FROM job_outbox WHERE message_id IN (701, 702) AND execution_id = 42").update();
        }
    }

    /** 同一条消息在租约期间不能被再次领取，成功后停止分发。无入参，无返回值。 */
    @Test
    void OnlyOneClaimCanMarkTheMessageSent() {
        ClaimedMessage message = transaction.Claim(10, 60).getFirst();
        assertThat(message.messageId()).isEqualTo(701);
        assertThat(message.executionId()).isEqualTo(42);
        assertThat(message.attemptNo()).isOne();
        assertThat(message.failureCount()).isZero();
        assertThat(transaction.Claim(10, 60)).isEmpty();
        assertThat(transaction.MarkSent(message)).isTrue();
        assertThat(transaction.MarkSent(message)).isFalse();
        assertThat(transaction.Claim(10, 60)).isEmpty();
    }

    /** 旧凭证和重复回调均不能覆盖新一轮结果，失败后须等到重发时间。无入参，无返回值。 */
    @Test
    void ExpiredClaimAndLateConfirmCannotOverwriteRetry() {
        ClaimedMessage first = transaction.Claim(1, 60).getFirst();
        jdbcClient.sql("UPDATE job_outbox SET lease_until = UTC_TIMESTAMP(6) WHERE message_id = 701").update();
        assertThat(transaction.MarkSent(first)).isFalse();

        ClaimedMessage second = transaction.Claim(1, 60).getFirst();
        assertThat(second.claimToken()).isNotEqualTo(first.claimToken());
        assertThat(transaction.MarkSent(first)).isFalse();
        assertThat(transaction.MarkFailed(first, "旧失败", 1000)).isFalse();
        assertThat(transaction.MarkFailed(second, "确认超时", 60000)).isTrue();
        assertThat(transaction.MarkFailed(second, "重复失败", 1000)).isFalse();
        assertThat(transaction.MarkSent(second)).isFalse();
        assertThat(transaction.Claim(1, 60)).isEmpty();

        jdbcClient.sql("UPDATE job_outbox SET next_send_at = UTC_TIMESTAMP(6) WHERE message_id = 701").update();
        ClaimedMessage retry = transaction.Claim(1, 60).getFirst();
        assertThat(retry.failureCount()).isOne();
        assertThat(retry.messageId()).isEqualTo(701);
        assertThat(retry.executionId()).isEqualTo(42);
        assertThat(retry.attemptNo()).isOne();
        assertThat(transaction.MarkSent(retry)).isTrue();
    }

    /** 另一连接持有首行锁时，分发器能直接领取下一条消息。无入参，无返回值。 */
    @Test
    void SkipTheRowLockedByAnotherDispatcher() throws SQLException {
        jdbcClient.sql("""
                INSERT INTO job_outbox (message_id, execution_id, attempt_no, status, created_at)
                VALUES (702, 42, 2, 'PENDING', UTC_TIMESTAMP(6))
                """).update();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT message_id FROM job_outbox WHERE message_id = 701 FOR UPDATE");
            assertThat(transaction.Claim(1, 60).getFirst().messageId()).isEqualTo(702);
            connection.rollback();
        }
        assertThat(transaction.Claim(1, 60).getFirst().messageId()).isEqualTo(701);
    }

    /**
     * 路由失败立即告警并等待到期，恢复后只发布一次。无返回值。
     *
     * @param dispatcher 消息分发器
     * @param admin 测试队列管理器
     * @param queue 当前测试的独立队列
     * @param rabbitTemplate 读取已投递消息的客户端
     * @param output 本次捕获的日志
     */
    @Test
    @EnabledIfSystemProperty(named = "dispatch.test.rabbit", matches = "true")
    @ExtendWith(OutputCaptureExtension.class)
    void DispatchAfterRouteRestored(@Autowired MessageDispatcher dispatcher, @Autowired AmqpAdmin admin,
                                    @Autowired Queue queue, @Autowired RabbitTemplate rabbitTemplate,
                                    CapturedOutput output) {
        admin.declareQueue(queue);
        try {
            admin.deleteQueue(queue.getName());
            dispatcher.Dispatch();
            assertThat(output.getAll()).contains("ERROR", "messageId=701", "NO_ROUTE");
            admin.declareQueue(queue);
            dispatcher.Dispatch();
            assertThat(rabbitTemplate.receive(queue.getName())).isNull();
            jdbcClient.sql("UPDATE job_outbox SET next_send_at = UTC_TIMESTAMP(6) WHERE message_id = 701").update();
            dispatcher.Dispatch();
            assertThat(rabbitTemplate.receive(queue.getName(), 3000)).isNotNull();
            dispatcher.Dispatch();
            assertThat(rabbitTemplate.receive(queue.getName())).isNull();
        } finally {
            admin.deleteQueue(queue.getName());
        }
    }
}
