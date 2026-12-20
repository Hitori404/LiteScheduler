package com.xq.litescheduler.messaging;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 在 MySQL 短事务内领取一批待发消息，按本轮凭证单独写回每条发布结果。
 */
@Component
public class MessageClaimTransaction {

    private final JdbcClient jdbcClient;

    /**
     * 设置访问待发消息表的客户端。
     *
     * @param jdbcClient 参与 Spring 事务的 JDBC 客户端
     */
    public MessageClaimTransaction(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /** 在开始分发前检查待发消息表是否已升级。无入参，无返回值。 */
    public void CheckSchema() {
        jdbcClient.sql("""
                SELECT message_id, execution_id, attempt_no, status, claim_token, lease_until,
                       failure_count, last_error, next_send_at, sent_at, dispatch_at
                FROM job_outbox LIMIT 0
                """).query().listOfRows();
    }

    /**
     * 按可领取时间锁定到期消息，跳过其他实例已经锁住的行。方法返回给分发器前提交事务。
     *
     * @param batchSize 一次最多领取的消息数
     * @param leaseSeconds 本轮领取的租约秒数
     * @return 已领取的消息及各自的新凭证，没有到期消息时返回空列表
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ClaimedMessage> Claim(int batchSize, int leaseSeconds) {
        List<ClaimedMessage> messages = jdbcClient.sql("""
                SELECT message_id, execution_id, attempt_no, failure_count, UUID() AS claim_token
                FROM job_outbox
                WHERE dispatch_at <= UTC_TIMESTAMP(6)
                ORDER BY dispatch_at, message_id
                LIMIT ? FOR UPDATE SKIP LOCKED
                """)
                .param(batchSize)
                .query(ClaimedMessage.class)
                .list();
        // 每行已经加锁，逐条写入本次领取独有的凭证和租约。
        for (ClaimedMessage message : messages) {
            jdbcClient.sql("""
                    UPDATE job_outbox
                    SET status = 'CLAIMED', claim_token = ?, lease_until = UTC_TIMESTAMP(6) + INTERVAL ? SECOND,
                        next_send_at = NULL
                    WHERE message_id = ?
                    """)
                    .params(message.claimToken(), leaseSeconds, message.messageId())
                    .update();
        }
        return messages;
    }

    /**
     * 在租约有效时记录发布成功并结束本轮领取。
     *
     * @param message 收到确认的消息及本轮凭证
     * @return 写入成功返回 true，领取失效或已写过结果时返回 false
     */
    public boolean MarkSent(ClaimedMessage message) {
        int updatedRows = jdbcClient.sql("""
                UPDATE job_outbox
                SET status = 'SENT', sent_at = UTC_TIMESTAMP(6), claim_token = NULL, lease_until = NULL
                WHERE message_id = ? AND claim_token = ? AND status = 'CLAIMED' AND lease_until > UTC_TIMESTAMP(6)
                """)
                .params(message.messageId(), message.claimToken())
                .update();
        return updatedRows == 1;
    }

    /**
     * 在同一条更新中累计失败次数、安排重发并释放租约，重复回写不会再次计数。
     *
     * @param message 发布失败的消息及本轮凭证
     * @param reason 最近的发布失败原因
     * @param delayMillis 从数据库当前时间起等待的毫秒数
     * @return 写入成功返回 true，领取失效或已写过结果时返回 false
     */
    public boolean MarkFailed(ClaimedMessage message, String reason, int delayMillis) {
        int updatedRows = jdbcClient.sql("""
                UPDATE job_outbox
                SET status = 'PENDING', failure_count = failure_count + 1, last_error = LEFT(?, 512),
                    next_send_at = UTC_TIMESTAMP(6) + INTERVAL ? MICROSECOND,
                    claim_token = NULL, lease_until = NULL
                WHERE message_id = ? AND claim_token = ? AND status = 'CLAIMED' AND lease_until > UTC_TIMESTAMP(6)
                """)
                .params(reason, delayMillis * 1000L, message.messageId(), message.claimToken())
                .update();
        return updatedRows == 1;
    }
}
