package com.xq.litescheduler.executor;

import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 接收共享队列的执行消息，按数据库处理结果手动确认本次投递。 */
@Component
@ConditionalOnExpression("${litescheduler.executor.enabled:${litescheduler.dispatch.enabled:true}}")
public class RabbitExecutionConsumer implements ChannelAwareMessageListener {

    private static final Logger logger = LoggerFactory.getLogger(RabbitExecutionConsumer.class);
    private final ObjectReader reader;
    private final ExecutionTransaction transaction;

    /**
     * 设置消息解析和执行事务。
     *
     * @param objectMapper 应用的 JSON 编解码器
     * @param transaction 提交领取、续租及结果的事务组件
     */
    public RabbitExecutionConsumer(ObjectMapper objectMapper, ExecutionTransaction transaction) {
        this.reader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.transaction = transaction;
    }

    /**
     * 复用发送端声明的队列，每个消费线程至多持有一条未确认消息。
     *
     * @param connectionFactory 共享 RabbitMQ 连接工厂
     * @param queue 发送端声明的持久化队列
     * @param autoStartup 是否随应用启动监听容器
     * @return 使用手动确认的执行器监听容器
     */
    @Bean
    public SimpleMessageListenerContainer ExecutionContainer(ConnectionFactory connectionFactory, Queue queue,
            @Value("${spring.rabbitmq.listener.simple.auto-startup:true}") boolean autoStartup) {
        transaction.CheckSchema();
        SimpleMessageListenerContainer container = new SimpleMessageListenerContainer(connectionFactory);
        container.setQueues(queue);
        container.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        container.setPrefetchCount(1);
        container.setAutoStartup(autoStartup);
        container.setMissingQueuesFatal(false);
        container.setMessageListener(this);
        return container;
    }

    /**
     * 核对三个编号，拒收已确认的坏消息。无返回值。
     *
     * @param delivery RabbitMQ 的本次投递
     * @param channel 本次投递所在的通道
     */
    @Override
    public void onMessage(Message delivery, Channel channel) throws IOException, InterruptedException {
        long tag = delivery.getMessageProperties().getDeliveryTag();
        ExecutionMessage message = null;
        try {
            message = ExecutionMessage.Parse(reader, delivery.getBody());
            Execute(message, channel);
            channel.basicAck(tag, false);
        } catch (InvalidExecutionMessageException exception) {
            logger.error("拒收执行消息，deliveryTag={}，消息={}，原因={}", tag, message, exception.getMessage());
            channel.basicReject(tag, false);
        }
    }

    /**
     * 保留本次投递和业务结果，数据库恢复后核对已提交状态。无返回值。
     *
     * @param message 本轮消息
     * @param channel 连接中断时由 RabbitMQ 重投未确认的消息
     */
    private void Execute(ExecutionMessage message, Channel channel) throws IOException, InterruptedException {
        JobExecution jobExecution = null;
        FutureTask<Void> work = null;
        try {
            // 数据库异常只暂停当前消费，不重新入队，也不重新启动已经执行过的业务。
            while (true) {
                try {
                    if (jobExecution == null) {
                        Optional<JobExecution> claimed = transaction.Claim(message);
                        if (claimed.isEmpty()) {
                            return;
                        }
                        jobExecution = claimed.get();
                    }
                    if (!transaction.IsActive(message)) {
                        return;
                    }
                    if (work == null) {
                        work = StartWork(message, jobExecution);
                    }
                    if (work.isCancelled()) {
                        Thread.sleep(1000);
                    } else if (AwaitResult(message, work)) {
                        return;
                    }
                } catch (DataAccessException | TransactionException exception) {
                    logger.error("执行数据库状态未知，暂停消费后重查，消息={}", message, exception);
                    if (!channel.isOpen()) {
                        throw new IOException("消费通道已断开，等待重投", exception);
                    }
                    Thread.sleep(1000);
                }
            }
        } finally {
            if (work != null) {
                work.cancel(true);
            }
        }
    }

    /** 根据消息和已提交的快照启动虚拟线程，返回可中断且保留业务结果的任务。 */
    private FutureTask<Void> StartWork(ExecutionMessage message, JobExecution jobExecution) {
        FutureTask<Void> work = new FutureTask<>(new Runnable() {
            /** 在事务外执行一次打印。无入参，无返回值。 */
            @Override
            public void run() {
                Print(message, jobExecution);
            }
        }, null);
        Thread.startVirtualThread(work);
        return work;
    }

    /** 根据消息和业务任务等待一个续租周期，仅结果提交成功时返回 true，其他情况需重查执行权。 */
    private boolean AwaitResult(ExecutionMessage message, FutureTask<Void> work) throws InterruptedException {
        Throwable failure = null;
        try {
            work.get(transaction.RenewalIntervalMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            if (!transaction.Renew(message)) {
                work.cancel(true);
            }
            return false;
        } catch (ExecutionException exception) {
            failure = exception.getCause();
        }
        return transaction.Finish(message, failure);
    }

    /**
     * 在领取事务提交后打印原计划的执行快照。无返回值。
     *
     * @param message 执行及尝试编号的来源
     * @param jobExecution 领取时读取的快照
     */
    protected void Print(ExecutionMessage message, JobExecution jobExecution) {
        logger.info("executionId={} attemptNo={} jobId={} jobName={} scheduledTime={}",
                message.executionId(), message.attemptNo(), jobExecution.jobId(),
                jobExecution.jobName(), jobExecution.scheduledTime());
    }
}
