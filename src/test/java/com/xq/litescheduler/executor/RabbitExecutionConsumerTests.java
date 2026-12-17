package com.xq.litescheduler.executor;

import com.rabbitmq.client.Channel;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/** 从 RabbitMQ 的投递和确认接口验证格式错误的消息，测试不需要外部服务。 */
class RabbitExecutionConsumerTests {

    /** 拒绝非法 JSON、重复字段、非正整数和越界编号，入参为消息正文，无返回值。 */
    @ParameterizedTest
    @ValueSource(strings = {"", "{", "null", "{}",
            "{\"messageId\":0,\"executionId\":42,\"attemptNo\":1}",
            "{\"messageId\":701,\"executionId\":-42,\"attemptNo\":1}",
            "{\"messageId\":701,\"executionId\":42,\"attemptNo\":1.5}",
            "{\"messageId\":701,\"executionId\":42,\"attemptNo\":\"1\"}",
            "{\"messageId\":701,\"executionId\":42,\"attemptNo\":2147483648}",
            "{\"messageId\":9223372036854775808,\"executionId\":42,\"attemptNo\":1}",
            "{\"messageId\":701,\"executionId\":42,\"attemptNo\":1,\"attemptNo\":2}",
            "{\"messageId\":701,\"executionId\":42,\"attemptNo\":1} {}"})
    void RejectMalformedDeliveryWithoutRequeue(String body) throws Exception {
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), null);
        Message delivery = new Message(body.getBytes(StandardCharsets.UTF_8));
        delivery.getMessageProperties().setDeliveryTag(99);
        Channel channel = mock(Channel.class);
        consumer.onMessage(delivery, channel);
        verify(channel).basicReject(99, false);
        verifyNoMoreInteractions(channel);
    }
}
