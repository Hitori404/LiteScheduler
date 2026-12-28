package com.xq.litescheduler.executor;

import com.rabbitmq.client.Channel;
import com.xq.litescheduler.messaging.BenchmarkDelivery;
import com.xq.litescheduler.common.TraceContext;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/** 接收共享队列的执行消息，按数据库处理结果手动确认本次投递。 */
@Slf4j
@Component
@ConditionalOnExpression("${litescheduler.executor.enabled:${litescheduler.dispatch.enabled:true}}")
public class RabbitExecutionConsumer implements ChannelAwareMessageListener {

    private final ObjectReader reader;
    private final ExecutionTransaction transaction;
    private final BenchmarkEvents benchmarkEvents;
    private final BenchmarkDelivery benchmarkDelivery;
    private final ProgramRunner runner;

    /**
     * 设置消息解析和执行事务。
     *
     * @param objectMapper 应用的 JSON 编解码器
     * @param transaction 提交领取、续租及结果的事务组件
     */
    public RabbitExecutionConsumer(ObjectMapper objectMapper, ExecutionTransaction transaction) {
        this(objectMapper, transaction, Optional.empty(), Optional.empty(), Optional.empty());
    }

    /** 未配置程序运行容器时仍支持普通消费和压测记录。 */
    public RabbitExecutionConsumer(ObjectMapper objectMapper, ExecutionTransaction transaction,
                                   Optional<BenchmarkEvents> benchmarkEvents,
                                   Optional<BenchmarkDelivery> benchmarkDelivery) {
        this(objectMapper, transaction, benchmarkEvents, benchmarkDelivery, Optional.empty());
    }

    /** 根据部署配置接入压测观察器、投递确认与程序运行容器。 */
    @Autowired
    public RabbitExecutionConsumer(ObjectMapper objectMapper, ExecutionTransaction transaction,
                                   Optional<BenchmarkEvents> benchmarkEvents,
                                   Optional<BenchmarkDelivery> benchmarkDelivery, Optional<ProgramRunner> runner) {
        this.runner = runner.orElse(null);
        this.benchmarkEvents = benchmarkEvents.orElse(null);
        this.benchmarkDelivery = benchmarkDelivery.orElse(null);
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
    @Bean("ExecutionContainer")
    public SimpleMessageListenerContainer executionContainer(ConnectionFactory connectionFactory, Queue queue,
            @Value("${spring.rabbitmq.listener.simple.auto-startup:true}") boolean autoStartup) {
        transaction.checkSchema();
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
        try (TraceContext scope = TraceContext.open()) {
            consume(delivery, channel);
        }
    }

    private void consume(Message delivery, Channel channel) throws IOException, InterruptedException {
        long tag = delivery.getMessageProperties().getDeliveryTag();
        ExecutionMessage message = null;
        try {
            message = ExecutionMessage.parse(reader, delivery.getBody());
            MDC.put("executionId", Long.toString(message.executionId()));
            execute(message, channel);
            if (benchmarkEvents != null) {
                benchmarkEvents.beforeAck(message);
            }
            channel.basicAck(tag, false);
            if (benchmarkDelivery != null) {
                benchmarkDelivery.afterAck(message.messageId(), delivery, channel);
            }
            if (benchmarkEvents != null) {
                benchmarkEvents.afterAck(message, Boolean.TRUE.equals(delivery.getMessageProperties().isRedelivered()));
            }
        } catch (InvalidExecutionMessageException exception) {
            log.error("拒收执行消息，deliveryTag={}，bodyId={}，消息={}，原因={}",
                    tag, UUID.nameUUIDFromBytes(delivery.getBody()), message, exception.getMessage());
            channel.basicReject(tag, false);
        }
    }

    /**
     * 保留本次投递和业务结果，数据库恢复后核对已提交状态。无返回值。
     *
     * @param message 本轮消息
     * @param channel 连接中断时由 RabbitMQ 重投未确认的消息
     */
    private void execute(ExecutionMessage message, Channel channel) throws IOException, InterruptedException {
        UUID deliveryToken = UUID.randomUUID();
        JobExecution jobExecution = null;
        FutureTask<ProgramResult> work = null;
        AtomicLong expires = new AtomicLong();
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
        ScheduledFuture<?> cancellation = null;
        try {
            // 数据库异常只暂停当前消费，不重新入队，也不重新启动已经执行过的业务。
            while (true) {
                try {
                    if (jobExecution == null) {
                        Optional<JobExecution> claimed = claim(message, deliveryToken);
                        if (claimed.isEmpty()) {
                            return;
                        }
                        jobExecution = claimed.get();
                        MDC.put("jobId", Long.toString(jobExecution.jobId()));
                    }
                    if (work != null && !work.isDone() && !transaction.renew(message)) {
                        work.cancel(true);
                    }
                    long checkedAt = System.nanoTime();
                    long leaseMicros = transaction.remainingLeaseMicros(message);
                    if (leaseMicros == 0) {
                        return;
                    }
                    long remainingNanos = TimeUnit.MICROSECONDS.toNanos(leaseMicros) - (System.nanoTime() - checkedAt);
                    if (remainingNanos <= 0 || work != null && work.isCancelled()) {
                        TimeUnit.SECONDS.sleep(1);
                        continue;
                    }
                    // 运行容器按 UTC 毫秒核对截止时间，先扣除数据库查询已经消耗的时间。
                    expires.set(System.currentTimeMillis() + TimeUnit.NANOSECONDS.toMillis(remainingNanos));
                    if (work == null) {
                        work = startWork(message, jobExecution, expires);
                    }
                    if (cancellation != null) {
                        cancellation.cancel(false);
                    }
                    cancellation = cancelAtDeadline(timer, work, remainingNanos);
                    if (waitAndFinish(message, work)) {
                        return;
                    }
                } catch (DataAccessException | TransactionException exception) {
                    log.error("执行数据库状态未知，暂停消费后重查，消息={}", message, exception);
                    if (!channel.isOpen()) {
                        throw new IOException("消费通道已断开，等待重投", exception);
                    }
                    TimeUnit.SECONDS.sleep(1);
                }
            }
        } finally {
            timer.shutdownNow();
            if (work != null) {
                work.cancel(true);
            }
        }
    }

    /**
     * 即使数据库调用阻塞，仍按上次确认的期限中断业务。消费确认始终等待数据库核对。
     *
     * @param timer 独立于数据库线程的计时器
     * @param work 仍在处理的业务任务
     * @param remainingNanos 以数据库为准的剩余纳秒数
     * @return 续租时可替换的中断计划
     */
    private ScheduledFuture<?> cancelAtDeadline(ScheduledExecutorService timer, FutureTask<?> work, long remainingNanos) {
        return timer.schedule(TraceContext.wrap(new Runnable() {
            /** 中断尚未完成的任务。无入参，无返回值。 */
            @Override
            public void run() {
                work.cancel(true);
            }
        }), remainingNanos, TimeUnit.NANOSECONDS);
    }

    /** 使用本次投递凭证领取消息，返回可执行的快照。已确认尝试冲突时告警并跳过。 */
    private Optional<JobExecution> claim(ExecutionMessage message, UUID deliveryToken) {
        try {
            return transaction.claim(message, deliveryToken, () -> runner != null && runner.ready());
        } catch (DuplicateKeyException exception) {
            if (!transaction.attemptExists(message)) {
                throw exception;
            }
            log.error("执行仍为 WAITING 但尝试记录已存在，领取已回滚，跳过重复执行，消息={}", message);
            return Optional.empty();
        }
    }

    /** 根据消息和已提交的快照启动虚拟线程，返回可中断且保留业务结果的任务。 */
    private FutureTask<ProgramResult> startWork(ExecutionMessage message, JobExecution jobExecution,
                                                AtomicLong expires) {
        FutureTask<ProgramResult> work = new FutureTask<>(() -> {
            if (jobExecution.resourceId() != null) {
                // 下载和语法检查可能耗时。真正启动前再复核数据库授权，且不能扩大本地已知租期。
                return runner.run(jobExecution, expires::get, () -> {
                    long before = System.currentTimeMillis();
                    long remaining = transaction.remainingLeaseMicros(message);
                    return Math.min(expires.get(), before + TimeUnit.MICROSECONDS.toMillis(remaining));
                });
            }
            if (benchmarkEvents != null) {
                benchmarkEvents.start(message);
            }
            print(message, jobExecution);
            return null;
        });
        TraceContext.start(work);
        return work;
    }

    /** 结果提交响应丢失后保留同一个 Future，重查租约后只重写该结果，绝不再次启动程序。 */
    private boolean waitAndFinish(ExecutionMessage message, FutureTask<ProgramResult> work) throws InterruptedException {
        try {
            ProgramResult result = work.get(transaction.renewalIntervalMillis(), TimeUnit.MILLISECONDS);
            return result == null ? transaction.finish(message, null) : transaction.finishProgram(message, result);
        } catch (TimeoutException | CancellationException exception) {
            return false;
        } catch (ExecutionException exception) {
            return transaction.finish(message, exception.getCause());
        }
    }

    /**
     * 在领取事务提交后打印原计划的执行快照。无返回值。
     *
     * @param message 执行及尝试编号的来源
     * @param jobExecution 领取时读取的快照
     */
    protected void print(ExecutionMessage message, JobExecution jobExecution) {
        log.info("executionId={} attemptNo={} jobId={} jobName={} scheduledTime={}",
                message.executionId(), message.attemptNo(), jobExecution.jobId(),
                jobExecution.jobName(), jobExecution.scheduledTime());
    }
}
