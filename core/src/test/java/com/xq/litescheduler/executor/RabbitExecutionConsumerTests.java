package com.xq.litescheduler.executor;

import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import com.xq.litescheduler.executor.mapper.ExecutionMapper;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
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
    @DisplayName("拒收格式不合法的执行消息且不重新入队")
    void rejectMalformedDeliveryWithoutRequeue(String body) throws Exception {
        ExecutionTransaction transaction = new ExecutionTransaction(mock(ExecutionMapper.class), 30, 300, 5);
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction);
        Message delivery = new Message(body.getBytes(StandardCharsets.UTF_8));
        delivery.getMessageProperties().setDeliveryTag(99);
        Channel channel = mock(Channel.class);
        consumer.onMessage(delivery, channel);
        verify(channel).basicReject(99, false);
        verifyNoMoreInteractions(channel);
    }

    /** 相同投递标签的不同坏消息仍有可区分的内容标识和拒收原因。入参为捕获日志，无返回值。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("异常投递日志区分消息标识和原因，不打印原始消息体")
    void identifyMalformedMessagesWithoutLoggingTheWholeBody(CapturedOutput output) throws Exception {
        rejectMalformedDeliveryWithoutRequeue("{\"messageId\":701,\"executionId\":42,\"attemptNo\":1,\"attemptNo\":2}");
        rejectMalformedDeliveryWithoutRequeue("{\"messageId\":701,\"executionId\":42,\"attemptNo\":1} {}");
        rejectMalformedDeliveryWithoutRequeue("{\"messageId\":701,\"executionId\":42,\"attemptNo\":{\"private\":true}}");
        assertThat(output.getAll()).contains("bodyId=", "重复字段", "尾随内容", "messageId=701").doesNotContain("private");
    }
}
