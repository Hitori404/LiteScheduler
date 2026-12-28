package com.xq.litescheduler.messaging;

import com.xq.litescheduler.messaging.mapper.MessageClaimMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 在 MySQL 短事务内领取一批待发消息，按本轮凭证单独写回每条发布结果。
 */
@Component
@RequiredArgsConstructor
public class MessageClaimTransaction {

    private final MessageClaimMapper mapper;

    /** 在开始分发前检查待发消息表是否已升级。无入参，无返回值。 */
    public void checkSchema() {
        mapper.checkSchema();
    }

    /**
     * 按可领取时间锁定到期消息，跳过其他实例已经锁住的行。方法返回给分发器前提交事务。
     *
     * @param batchSize 一次最多领取的消息数
     * @param leaseSeconds 本轮领取的租约秒数
     * @return 已领取的消息及各自的新凭证，没有到期消息时返回空列表
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public List<ClaimedMessage> claim(int batchSize, int leaseSeconds) {
        List<ClaimedMessage> messages = mapper.lockDue(batchSize);
        // 每行已经加锁，逐条写入本次领取独有的凭证和租约。
        for (ClaimedMessage message : messages) {
            mapper.claim(message, leaseSeconds);
        }
        return messages;
    }

    /**
     * 在租约有效时记录发布成功并结束本轮领取。
     *
     * @param message 收到确认的消息及本轮凭证
     * @return 写入成功返回 true，领取失效或已写过结果时返回 false
     */
    public boolean markSent(ClaimedMessage message) {
        int updatedRows = mapper.markSent(message);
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
    public boolean markFailed(ClaimedMessage message, String reason, int delayMillis) {
        int updatedRows = mapper.markFailed(message, reason, delayMillis * 1000L);
        return updatedRows == 1;
    }
}
