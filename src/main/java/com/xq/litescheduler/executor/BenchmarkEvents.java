package com.xq.litescheduler.executor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/** 独立压测库的入口事件。保留原始事件以发现同一消息重发和同一执行重复进入业务。 */
@Component
@ConditionalOnProperty(name = "litescheduler.benchmark.enabled", havingValue = "true")
public class BenchmarkEvents implements MessagePostProcessor {

    private static final Logger logger = LoggerFactory.getLogger(BenchmarkEvents.class);
    private final JdbcClient jdbcClient;
    private final ObjectReader reader;
    private final boolean verifyAck;

    /** JDBC 提供时间，模板注册观察器，JSON 编解码器读取消息编号。verifyAck 只用于故障演练。 */
    public BenchmarkEvents(JdbcClient jdbcClient, RabbitTemplate rabbitTemplate, ObjectMapper objectMapper,
                           @Value("${litescheduler.benchmark.verify-ack:false}") boolean verifyAck) {
        this.verifyAck = verifyAck;
        this.jdbcClient = jdbcClient;
        this.reader = objectMapper.reader();
        jdbcClient.sql("SELECT observed_at FROM benchmark_event LIMIT 0").query().listOfRows();
        rabbitTemplate.addBeforePublishPostProcessors(this);
    }

    /** 每次调用发布前记录原消息中的三个编号，返回未改动的 AMQP 消息。 */
    @Override
    public Message postProcessMessage(Message message) {
        Record("PUBLISH", ExecutionMessage.Parse(reader, message.getBody()));
        return message;
    }

    /** 在日志业务入口记录当前尝试的编号和数据库时间。 */
    public void Start(ExecutionMessage message) {
        Record("START", message);
    }

    /** 故障演练持有命名锁时，将指定消息暂留在结果提交后、确认消费前，最长等待 30 秒。 */
    public void BeforeAck(ExecutionMessage message) throws InterruptedException {
        if (!verifyAck || !HoldRequested()) {
            return;
        }
        Record("ACK_WAIT", message);
        // 给演练进程时间终止容器，演练提前结束时也能自动解除等待。
        for (int check = 0; check < 300 && HoldRequested(); check++) {
            Thread.sleep(100);
        }
    }

    /** 只有独立观察连接主动持有演练锁时才延迟确认。 */
    private boolean HoldRequested() {
        return jdbcClient.sql("SELECT IS_USED_LOCK('lite_hold_ack') IS NOT NULL").query(Boolean.class).single();
    }

    /** 在手动确认返回后记录消息编号，redelivered 用于区分真实重投和分发器再次发布。 */
    public void AfterAck(ExecutionMessage message, boolean redelivered) {
        if (verifyAck) {
            Record(redelivered ? "REDELIVERED_ACK" : "ACK", message);
        }
    }

    /** 按事件类型和消息编号追加事件。采集异常由报告检测，避免触发额外的业务重试。 */
    private void Record(String eventType, ExecutionMessage message) {
        try {
            jdbcClient.sql("""
                    INSERT INTO benchmark_event (event_type, execution_id, message_id, attempt_no, observed_at)
                    VALUES (?, ?, ?, ?, UTC_TIMESTAMP(6))
                    """).params(eventType, message.executionId(), message.messageId(), message.attemptNo()).update();
        } catch (RuntimeException exception) {
            logger.error("压测事件未记录，类型={}，消息={}", eventType, message, exception);
        }
    }
}
