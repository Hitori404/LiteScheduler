package com.xq.litescheduler.executor;

import com.xq.litescheduler.executor.mapper.BenchmarkEventMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/** 独立压测库的入口事件。保留原始事件以发现同一消息重发和同一执行重复进入业务。 */
@Component
@Slf4j
@ConditionalOnProperty(name = "litescheduler.benchmark.enabled", havingValue = "true")
public class BenchmarkEvents implements MessagePostProcessor {

    private final BenchmarkEventMapper mapper;
    private final ObjectReader reader;
    private final boolean verifyAck;

    /** 数据库提供时间，模板注册观察器，JSON 编解码器读取消息编号。verifyAck 只用于故障演练。 */
    public BenchmarkEvents(BenchmarkEventMapper mapper, RabbitTemplate rabbitTemplate, ObjectMapper objectMapper,
                           @Value("${litescheduler.benchmark.verify-ack:false}") boolean verifyAck) {
        this.verifyAck = verifyAck;
        this.mapper = mapper;
        this.reader = objectMapper.reader();
        mapper.checkSchema();
        rabbitTemplate.addBeforePublishPostProcessors(this);
    }

    /** 每次调用发布前记录原消息中的三个编号，返回未改动的 AMQP 消息。 */
    @Override
    public Message postProcessMessage(Message message) {
        record("PUBLISH", ExecutionMessage.parse(reader, message.getBody()));
        return message;
    }

    /** 在日志业务入口记录当前尝试的编号和数据库时间。 */
    public void start(ExecutionMessage message) {
        record("START", message);
    }

    /** 故障演练持有命名锁时，将指定消息暂留在结果提交后、确认消费前，最长等待 30 秒。 */
    public void beforeAck(ExecutionMessage message) throws InterruptedException {
        if (!verifyAck || !holdRequested()) {
            return;
        }
        record("ACK_WAIT", message);
        // 给演练进程时间终止容器，演练提前结束时也能自动解除等待。
        for (int check = 0; check < 300 && holdRequested(); check++) {
            Thread.sleep(100);
        }
    }

    /** 只有独立观察连接主动持有演练锁时才延迟确认。 */
    private boolean holdRequested() {
        return mapper.isHoldRequested();
    }

    /** 在手动确认返回后记录消息编号，redelivered 用于区分真实重投和分发器再次发布。 */
    public void afterAck(ExecutionMessage message, boolean redelivered) {
        if (verifyAck) {
            record(redelivered ? "REDELIVERED_ACK" : "ACK", message);
        }
    }

    /** 按事件类型和消息编号追加事件。采集异常由报告检测，避免触发额外的业务重试。 */
    private void record(String eventType, ExecutionMessage message) {
        try {
            mapper.insertEvent(eventType, message);
        } catch (RuntimeException exception) {
            log.error("压测事件未记录，类型={}，消息={}", eventType, message, exception);
        }
    }
}
