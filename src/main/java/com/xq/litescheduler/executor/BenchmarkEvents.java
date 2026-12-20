package com.xq.litescheduler.executor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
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

    /** 用数据库记录时间，在发送模板上注册观察器，使用应用的 JSON 编解码器读取消息编号。 */
    public BenchmarkEvents(JdbcClient jdbcClient, RabbitTemplate rabbitTemplate, ObjectMapper objectMapper) {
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
