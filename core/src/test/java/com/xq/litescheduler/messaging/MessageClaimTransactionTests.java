package com.xq.litescheduler.messaging;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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

    private final JdbcClient jdbcClient;
    private final MessageClaimTransaction transaction;
    private final DataSource dataSource;
    private boolean inserted;

    @Autowired
    MessageClaimTransactionTests(JdbcClient jdbcClient, MessageClaimTransaction transaction, DataSource dataSource) {
        this.jdbcClient = jdbcClient;
        this.transaction = transaction;
        this.dataSource = dataSource;
    }

    /** 确认待发消息表为空后插入一条首次尝试。无入参，无返回值。 */
    @BeforeEach
    void prepareMessage() {
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_outbox").query(Long.class).single()).isZero();
        jdbcClient.sql("""
                INSERT INTO job_outbox (message_id, execution_id, attempt_no, status, created_at)
                VALUES (701, 42, 1, 'PENDING', UTC_TIMESTAMP(6))
                """).update();
        inserted = true;
    }

    /** 仅清理本用例插入的记录。无入参，无返回值。 */
    @AfterEach
    void removeMessage() {
        if (inserted) {
            jdbcClient.sql("DELETE FROM job_outbox WHERE message_id IN (701, 702) AND execution_id = 42").update();
        }
    }

    /** 同一条消息在租约期间不能被再次领取，成功后停止分发。无入参，无返回值。 */
    @Test
    @DisplayName("租约有效期间只有一次领取能标记消息发送成功")
    void onlyOneClaimCanMarkTheMessageSent() {
        ClaimedMessage message = transaction.claim(10, 60).getFirst();
        assertThat(message.messageId()).isEqualTo(701);
        assertThat(message.executionId()).isEqualTo(42);
        assertThat(message.attemptNo()).isOne();
        assertThat(message.failureCount()).isZero();
        assertThat(transaction.claim(10, 60)).isEmpty();
        assertThat(transaction.markSent(message)).isTrue();
        assertThat(transaction.markSent(message)).isFalse();
        assertThat(transaction.claim(10, 60)).isEmpty();
    }

    /** 旧凭证和重复回调均不能覆盖新一轮结果，失败后须等到重发时间。无入参，无返回值。 */
    @Test
    @DisplayName("旧凭证和迟到确认不能覆盖重试结果")
    void expiredClaimAndLateConfirmCannotOverwriteRetry() {
        ClaimedMessage first = transaction.claim(1, 60).getFirst();
        jdbcClient.sql("UPDATE job_outbox SET lease_until = UTC_TIMESTAMP(6) WHERE message_id = 701").update();
        assertThat(transaction.markSent(first)).isFalse();

        ClaimedMessage second = transaction.claim(1, 60).getFirst();
        assertThat(second.claimToken()).isNotEqualTo(first.claimToken());
        assertThat(transaction.markSent(first)).isFalse();
        assertThat(transaction.markFailed(first, "旧失败", 1000)).isFalse();
        assertThat(transaction.markFailed(second, "确认超时", 60000)).isTrue();
        assertThat(transaction.markFailed(second, "重复失败", 1000)).isFalse();
        assertThat(transaction.markSent(second)).isFalse();
        assertThat(transaction.claim(1, 60)).isEmpty();

        jdbcClient.sql("UPDATE job_outbox SET next_send_at = UTC_TIMESTAMP(6) WHERE message_id = 701").update();
        ClaimedMessage retry = transaction.claim(1, 60).getFirst();
        assertThat(retry.failureCount()).isOne();
        assertThat(retry.messageId()).isEqualTo(701);
        assertThat(retry.executionId()).isEqualTo(42);
        assertThat(retry.attemptNo()).isOne();
        assertThat(transaction.markSent(retry)).isTrue();
    }

    /** 另一连接持有首行锁时，分发器能直接领取下一条消息。无入参，无返回值。 */
    @Test
    @DisplayName("首条待发消息被锁定时直接领取下一条")
    void skipTheRowLockedByAnotherDispatcher() throws SQLException {
        jdbcClient.sql("""
                INSERT INTO job_outbox (message_id, execution_id, attempt_no, status, created_at)
                VALUES (702, 42, 2, 'PENDING', UTC_TIMESTAMP(6))
                """).update();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT message_id FROM job_outbox WHERE message_id = 701 FOR UPDATE");
            assertThat(transaction.claim(1, 60).getFirst().messageId()).isEqualTo(702);
            connection.rollback();
        }
        assertThat(transaction.claim(1, 60).getFirst().messageId()).isEqualTo(701);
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
    @DisplayName("路由失败立即告警，恢复且到达重发时间后只发布一次")
    void dispatchAfterRouteRestored(@Autowired MessageDispatcher dispatcher, @Autowired AmqpAdmin admin,
                                    @Autowired Queue queue, @Autowired RabbitTemplate rabbitTemplate,
                                    CapturedOutput output) {
        admin.declareQueue(queue);
        try {
            admin.deleteQueue(queue.getName());
            dispatcher.dispatch();
            assertThat(output.getAll()).contains("ERROR", "messageId=701", "NO_ROUTE");
            admin.declareQueue(queue);
            dispatcher.dispatch();
            assertThat(rabbitTemplate.receive(queue.getName())).isNull();
            jdbcClient.sql("UPDATE job_outbox SET next_send_at = UTC_TIMESTAMP(6) WHERE message_id = 701").update();
            dispatcher.dispatch();
            assertThat(rabbitTemplate.receive(queue.getName(), 3000)).isNotNull();
            dispatcher.dispatch();
            assertThat(rabbitTemplate.receive(queue.getName())).isNull();
        } finally {
            admin.deleteQueue(queue.getName());
        }
    }
}
