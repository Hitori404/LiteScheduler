package com.xq.litescheduler.messaging;

import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;

/** 同一消息的每次重发都需要独立的消费确认。结果不明时保留明细。 */
@Component
@ConditionalOnProperty(name = "litescheduler.console.enabled", havingValue = "true")
public class BenchmarkDelivery {
    private static final Logger logger = LoggerFactory.getLogger(BenchmarkDelivery.class);
    private static final String header = "x-benchmark-delivery";
    private final JdbcClient jdbc;

    public BenchmarkDelivery(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void beforePublish(ClaimedMessage claim, Message outgoing) {
        boolean tracked = jdbc.sql("""
                SELECT b.job_id IS NOT NULL
                FROM job_outbox o JOIN job_execution e USING (execution_id)
                LEFT JOIN benchmark_job b USING (job_id)
                WHERE o.message_id = ? AND o.status = 'CLAIMED' AND o.claim_token = ?
                FOR UPDATE OF o
                """).params(claim.messageId(), claim.claimToken()).query(Boolean.class).optional()
                .orElseThrow(() -> new IllegalStateException("消息领取凭证已失效"));
        if (tracked) {
            jdbc.sql("INSERT INTO benchmark_delivery (message_id, claim_token) VALUES (?, ?)")
                    .params(claim.messageId(), claim.claimToken()).update();
            outgoing.getMessageProperties().setHeader(header, claim.claimToken());
        }
    }

    public void afterAck(long messageId, Message delivery, Channel channel) throws IOException {
        String token = delivery.getMessageProperties().getHeader(header);
        if (token == null) return;
        // basicAck 本身是单向指令。在同一通道等同步 RPC 成功，才将本次投递标记为已确认。
        channel.basicQos(1);
        try {
            jdbc.sql("""
                    UPDATE benchmark_delivery SET acked_at = UTC_TIMESTAMP(6)
                    WHERE message_id = ? AND claim_token = ? AND acked_at IS NULL
                    """).params(messageId, token).update();
        } catch (DataAccessException ex) {
            logger.warn("消费确认记录失败，保留压测明细，messageId={}", messageId);
        }
    }
}
