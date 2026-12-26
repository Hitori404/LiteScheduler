package com.xq.litescheduler.messaging;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用真实 RabbitMQ 的独立队列验证消息内容和发布结果。 */
@SpringBootTest(classes = RabbitMessageSenderTests.RabbitConfiguration.class,
        properties = "litescheduler.dispatch.queue=dispatch-test-${random.uuid}")
@EnabledIfSystemProperty(named = "dispatch.test.rabbit", matches = "true")
class RabbitMessageSenderTests {

    /** 仅导入发送组件和自动配置，不启动后台分发。 */
    @EnableAutoConfiguration
    @Import(RabbitMessageSender.class)
    static class RabbitConfiguration {
    }

    @Autowired
    private RabbitMessageSender sender;
    @Autowired
    private RabbitTemplate rabbitTemplate;
    @Autowired
    private Queue queue;
    @Autowired
    private AmqpAdmin admin;
    @Autowired
    private ObjectMapper objectMapper;

    /** 删除当前测试专属的随机队列。无入参，无返回值。 */
    @AfterEach
    void RemoveQueue() {
        admin.deleteQueue(queue.getName());
    }

    /** 真实队列只收到三个业务字段，领取凭证和失败次数留在本地。无入参，无返回值。 */
    @Test
    void ConfirmPersistentMessageWithOnlyThreeFields() throws InterruptedException {
        admin.declareQueue(queue);
        ClaimedMessage message = new ClaimedMessage(701, 42, 1, 11, "private-token");
        assertThat(sender.Publish(message)).isEmpty();

        Message received = rabbitTemplate.receive(queue.getName(), 3000);
        assertThat(received).isNotNull();
        assertThat(received.getMessageProperties().getReceivedDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
        assertThat(received.getMessageProperties().getContentType()).isEqualTo("application/json");
        assertThat(objectMapper.readTree(received.getBody())).isEqualTo(objectMapper.readTree("""
                {"messageId":701,"executionId":42,"attemptNo":1}
                """));
    }

    /** 删除路由目标后，即使交换机肯定确认也必须报告退回。无入参，无返回值。 */
    @Test
    void ReturnedMessageOverridesPositiveConfirm() throws InterruptedException {
        admin.declareQueue(queue);
        admin.deleteQueue(queue.getName());
        ClaimedMessage message = new ClaimedMessage(701, 42, 1, 0, "token");
        PublishFailure failure = sender.Publish(message).orElseThrow();
        assertThat(failure.unroutable()).isTrue();
        assertThat(failure.reason()).contains("NO_ROUTE");
    }
}
