package com.xq.litescheduler.messaging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;

/** 在 RabbitMQ 客户端边界模拟无法稳定复现的确认时序。 */
class PublisherConfirmTests {

    private final ClaimedMessage message = new ClaimedMessage(701, 42, 1, 0, "token");

    /**
     * 以统一的测试队列和序列化方式创建发送组件。
     *
     * @param rabbitTemplate 控制确认时序的测试客户端
     * @param timeoutMillis 当前用例的确认时限
     * @return 待测试的发送组件
     */
    private RabbitMessageSender createSender(RabbitTemplate rabbitTemplate, int timeoutMillis) {
        return new RabbitMessageSender(rabbitTemplate, new ObjectMapper(), "test", timeoutMillis);
    }

    /** 已经收到退回但确认丢失时，不必等满 10 秒确认时限。无入参，无返回值。 */
    @Test
    @Timeout(3)
    @DisplayName("收到路由退回时无需等待丢失的发布确认")
    void returnWithoutConfirmIsStillUnroutable() throws InterruptedException {
        RabbitTemplate rabbitTemplate = new RabbitTemplate() {
            /** 模拟退回且没有确认。入参依次为交换机、路由键、消息及关联数据，无返回值。 */
            @Override
            public void send(String exchange, String routingKey, Message outgoing, CorrelationData correlation) {
                correlation.setReturned(new ReturnedMessage(outgoing, 312, "NO_ROUTE", exchange, routingKey));
            }
        };
        RabbitMessageSender sender = createSender(rabbitTemplate, 10000);
        assertThat(sender.publish(message).orElseThrow().unroutable()).isTrue();
    }

    /** 等待超时后返回失败，迟到确认没有新的回写入口。无入参，无返回值。 */
    @Test
    @DisplayName("等待确认超时后迟到的成功确认不改变失败结果")
    void timeoutIsFinalEvenWhenConfirmArrivesLater() throws InterruptedException {
        class PendingRabbitTemplate extends RabbitTemplate {
            private CorrelationData pending;

            /** 暂存关联数据。入参依次为交换机、路由键、消息及关联数据，无返回值。 */
            @Override
            public void send(String exchange, String routingKey, Message outgoing, CorrelationData correlation) {
                pending = correlation;
            }
        }
        PendingRabbitTemplate rabbitTemplate = new PendingRabbitTemplate();
        RabbitMessageSender sender = createSender(rabbitTemplate, 5);
        PublishFailure failure = sender.publish(message).orElseThrow();
        rabbitTemplate.pending.getFuture().complete(new CorrelationData.Confirm(true, null));
        assertThat(failure.reason()).contains("超时");
        assertThat(failure.unroutable()).isFalse();
    }

    /** Broker 拒绝消息且未提供具体原因时仍须重发。无入参，无返回值。 */
    @Test
    @DisplayName("消息代理拒绝发布且无详细原因时仍记录失败")
    void negativeConfirmIsFailure() throws InterruptedException {
        RabbitTemplate rabbitTemplate = new RabbitTemplate() {
            /** 模拟拒绝发布。入参依次为交换机、路由键、消息及关联数据，无返回值。 */
            @Override
            public void send(String exchange, String routingKey, Message outgoing, CorrelationData correlation) {
                correlation.getFuture().complete(new CorrelationData.Confirm(false, null));
            }
        };
        RabbitMessageSender sender = createSender(rabbitTemplate, 5);
        assertThat(sender.publish(message).orElseThrow().reason()).contains("NACK");
    }

    /** 禁止在无法识别退回消息的配置下分发，避免把退回当成功。无入参，无返回值。 */
    @Test
    @DisplayName("未开启退回通知时拒绝启动分发器")
    void rejectDisabledPublisherReturns() {
        CachingConnectionFactory connectionFactory = new CachingConnectionFactory();
        connectionFactory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        RabbitTemplate rabbitTemplate = new RabbitTemplate(connectionFactory);
        rabbitTemplate.setMandatory(true);
        RabbitMessageSender sender = createSender(rabbitTemplate, 3000);
        try {
            sender.checkConfiguration();
            fail("禁用 publisher-returns 时不能启动分发器");
        } catch (IllegalStateException exception) {
            assertThat(exception).hasMessageContaining("publisher-returns");
        } finally {
            connectionFactory.destroy();
        }
    }
}
