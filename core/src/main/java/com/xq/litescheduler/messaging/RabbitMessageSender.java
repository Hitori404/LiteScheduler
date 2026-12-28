package com.xq.litescheduler.messaging;

import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 将执行尝试发布到共享的 RabbitMQ 队列并等待本次发布确认。 */
@Component
public class RabbitMessageSender {

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final String queueName;
    private final int confirmTimeoutMillis;
    private final BenchmarkDelivery benchmarkDelivery;

    /**
     * 设置 RabbitMQ 连接、序列化方式和等待上限。
     *
     * @param rabbitTemplate 启用关联确认和退回的发送模板
     * @param objectMapper JSON 编码器
     * @param queueName 实例共享的执行队列名
     * @param confirmTimeoutMillis 等待确认的最长毫秒数
     */
    public RabbitMessageSender(RabbitTemplate rabbitTemplate, ObjectMapper objectMapper,
                               @Value("${litescheduler.dispatch.queue}") String queueName,
                               @Value("${litescheduler.dispatch.confirm-timeout-ms}") int confirmTimeoutMillis) {
        this(rabbitTemplate, objectMapper, queueName, confirmTimeoutMillis, Optional.empty());
    }

    /** 在启用批次跟踪的部署中，发布前额外记录本次投递凭证。 */
    @Autowired
    public RabbitMessageSender(RabbitTemplate rabbitTemplate, ObjectMapper objectMapper,
                               @Value("${litescheduler.dispatch.queue}") String queueName,
                               @Value("${litescheduler.dispatch.confirm-timeout-ms}") int confirmTimeoutMillis,
                               Optional<BenchmarkDelivery> benchmarkDelivery) {
        this.benchmarkDelivery = benchmarkDelivery.orElse(null);
        this.rabbitTemplate = rabbitTemplate;
        this.objectMapper = objectMapper;
        this.queueName = queueName;
        this.confirmTimeoutMillis = confirmTimeoutMillis;
    }

    /** 确保发送端能同时观察确认和退回，避免误判发布成功。无入参，无返回值。 */
    public void checkConfiguration() {
        if (queueName.isBlank() || confirmTimeoutMillis <= 0) {
            throw new IllegalArgumentException("消息队列名不能为空，confirm-timeout-ms 必须大于 0");
        }
        ConnectionFactory connectionFactory = rabbitTemplate.getConnectionFactory();
        if (!connectionFactory.isPublisherConfirms() || !connectionFactory.isPublisherReturns()
                || !Boolean.TRUE.equals(rabbitTemplate.isMandatoryFor(new Message(new byte[0])))) {
            throw new IllegalStateException("消息分发需要 publisher-confirm-type=correlated、"
                    + "publisher-returns=true 和 template.mandatory=true");
        }
    }

    /**
     * 由 Spring 在建立连接时声明所有实例共享的队列。无入参。
     *
     * @return 持久化的 Quorum Queue 定义
     */
    @Bean("ExecutionQueue")
    public Queue executionQueue() {
        return QueueBuilder.durable(queueName).quorum().build();
    }

    /**
     * 通过默认交换机发送持久化消息。只有等待确认的线程返回结果，迟到的确认不写数据库。
     *
     * @param message 已提交领取事务的消息
     * @return 路由且确认成功时返回空结果，否则返回本次失败原因
     * @throws InterruptedException 停机等原因中断等待，保留租约供后续接管
     */
    public Optional<PublishFailure> publish(ClaimedMessage message) throws InterruptedException {
        byte[] body = objectMapper.writeValueAsBytes(Map.of("messageId", message.messageId(),
                "executionId", message.executionId(), "attemptNo", message.attemptNo()));
        Message outgoing = MessageBuilder.withBody(body)
                .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .build();
        CompletableFuture<ReturnedMessage> routeFailure = new CompletableFuture<>();
        CorrelationData correlation = new CorrelationData() {
            /**
             * 退回已说明无法路由，唤醒等待中的发送线程。无返回值。
             *
             * @param returnedMessage 本次发布被退回的消息
             */
            @Override
            public void setReturned(ReturnedMessage returnedMessage) {
                super.setReturned(returnedMessage);
                routeFailure.complete(returnedMessage);
            }
        };
        String failureReason = null;
        if (benchmarkDelivery != null) {
            benchmarkDelivery.beforePublish(message, outgoing);
        }
        try {
            rabbitTemplate.send("", queueName, outgoing, correlation);
            Object result = CompletableFuture.anyOf(routeFailure, correlation.getFuture())
                    .get(confirmTimeoutMillis, TimeUnit.MILLISECONDS);
            if (result instanceof CorrelationData.Confirm confirm && !confirm.ack()) {
                failureReason = "RabbitMQ NACK";
                if (confirm.reason() != null) {
                    failureReason += "，" + confirm.reason();
                }
            }
        } catch (TimeoutException exception) {
            failureReason = "RabbitMQ 发布确认超时";
        } catch (AmqpException | ExecutionException exception) {
            failureReason = exception.toString();
        }
        // 退回优先于确认和超时，避免把无法路由的消息当成已发送或普通超时。
        ReturnedMessage returned = correlation.getReturned();
        if (returned != null) {
            String reason = "RabbitMQ 无法路由到 " + queueName + "，" + returned.getReplyText();
            return Optional.of(new PublishFailure(reason, true));
        }
        if (failureReason != null) {
            return Optional.of(new PublishFailure(failureReason, false));
        }
        return Optional.empty();
    }
}
