package com.xq.litescheduler.executor;

import com.rabbitmq.client.Channel;
import com.xq.litescheduler.executor.mapper.ExecutionMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.TransientDataAccessResourceException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 从 RabbitMQ 的投递和确认接口验证格式错误的消息，测试不需要外部服务。 */
class RabbitExecutionConsumerTests {

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(15)
    @DisplayName("程序结果写回应答丢失后复核租约，只重交原结果且不重复启动程序")
    void lostResultReplyRechecksLeaseAndOnlyResubmitsTheOriginalResult(boolean committed) throws Exception {
        ExecutionTransaction transaction = mock(ExecutionTransaction.class);
        ProgramRunner runner = mock(ProgramRunner.class);
        ExecutionMessage message = new ExecutionMessage(701, 42, 1);
        JobExecution job = new JobExecution(7, "月报", Instant.EPOCH, 501L, "[\"月 报\"]");
        ProgramResult result = new ProgramResult(7, 1000, 2000);
        when(transaction.claim(eq(message), any(), any())).thenReturn(Optional.of(job));
        when(transaction.remainingLeaseMicros(message)).thenReturn(5_000_000L, 5_000_000L, committed ? 0L : 3_000_000L);
        when(transaction.renewalIntervalMillis()).thenReturn(1500L);
        when(runner.run(eq(job), any(), any())).thenAnswer(invocation -> {
            assertThat(MDC.get("executionId")).isEqualTo("42");
            assertThat(MDC.get("jobId")).isEqualTo("7");
            LongSupplier confirm = invocation.getArgument(2);
            assertThat(confirm.getAsLong()).isGreaterThan(System.currentTimeMillis());
            return result;
        });
        when(transaction.finishProgram(message, result))
                .thenThrow(new TransientDataAccessResourceException("写回应答中断")).thenReturn(true);
        RabbitExecutionConsumer consumer = new RabbitExecutionConsumer(new ObjectMapper(), transaction,
                Optional.empty(), Optional.empty(), Optional.of(runner));
        Channel channel = mock(Channel.class);
        when(channel.isOpen()).thenReturn(true);
        consumer.onMessage(new Message("{\"messageId\":701,\"executionId\":42,\"attemptNo\":1}"
                .getBytes(StandardCharsets.UTF_8)), channel);
        verify(runner).run(eq(job), any(), any());
        verify(transaction, times(committed ? 1 : 2)).finishProgram(message, result);
        verify(transaction, never()).finish(any(), any());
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
