package com.xq.litescheduler.executor;

import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.amqp.core.Message;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 从 RabbitMQ 的投递和确认接口验证格式错误的消息，测试不需要外部服务。 */
class RabbitExecutionConsumerTests {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(15)
    void lostResultReplyRechecksLeaseAndOnlyResubmitsTheOriginalResult(boolean committed) throws Exception {
        var transaction = mock(ExecutionTransaction.class);
        var runner = mock(ProgramRunner.class);
        var message = new ExecutionMessage(701, 42, 1);
        var job = new JobExecution(7, "月报", Instant.EPOCH, 501L, "[\"月 报\"]");
        var result = new ProgramResult(7, 1000, 2000);
        when(transaction.Claim(eq(message), any(), any())).thenReturn(Optional.of(job));
        when(transaction.RemainingLeaseMicros(message)).thenReturn(5_000_000L, 5_000_000L, committed ? 0L : 3_000_000L);
        when(transaction.RenewalIntervalMillis()).thenReturn(1500L);
        when(runner.run(eq(job), any(), any())).thenAnswer(invocation -> {
            LongSupplier confirm = invocation.getArgument(2);
            assertThat(confirm.getAsLong()).isGreaterThan(System.currentTimeMillis());
            return result;
        });
        when(transaction.finishProgram(message, result))
                .thenThrow(new TransientDataAccessResourceException("写回应答中断")).thenReturn(true);
        var consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction);
        ReflectionTestUtils.setField(consumer, "runner", runner);
        var channel = mock(Channel.class);
        when(channel.isOpen()).thenReturn(true);
        consumer.onMessage(new Message("{\"messageId\":701,\"executionId\":42,\"attemptNo\":1}"
                .getBytes(StandardCharsets.UTF_8)), channel);
        verify(runner).run(eq(job), any(), any());
        verify(transaction, times(committed ? 1 : 2)).finishProgram(message, result);
        verify(transaction, never()).Finish(any(), any());
        verify(channel).basicAck(0, false);
    }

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
        ExecutionTransaction transaction = new ExecutionTransaction(mock(JdbcClient.class), 30, 300, 5);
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
    void IdentifyMalformedMessagesWithoutLoggingTheWholeBody(CapturedOutput output) throws Exception {
        RejectMalformedDeliveryWithoutRequeue("{\"messageId\":701,\"executionId\":42,\"attemptNo\":1,\"attemptNo\":2}");
        RejectMalformedDeliveryWithoutRequeue("{\"messageId\":701,\"executionId\":42,\"attemptNo\":1} {}");
        RejectMalformedDeliveryWithoutRequeue("{\"messageId\":701,\"executionId\":42,\"attemptNo\":{\"private\":true}}");
        assertThat(output.getAll()).contains("bodyId=", "重复字段", "尾随内容", "messageId=701").doesNotContain("private");
    }
}
