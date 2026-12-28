package com.xq.litescheduler.messaging;

import com.xq.litescheduler.common.TraceContext;
import jakarta.annotation.PostConstruct;
import org.slf4j.MDC;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** 分批领取已提交的消息，逐条等待 RabbitMQ 确认并记录发布结果。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "litescheduler.dispatch.enabled", havingValue = "true", matchIfMissing = true)
public class MessageDispatcher {


    private final MessageClaimTransaction messageClaimTransaction;
    private final RabbitMessageSender rabbitMessageSender;
    private final int batchSize;
    private final int leaseSeconds;

    /**
     * 设置分发所需的数据库、队列及批量参数。
     *
     * @param messageClaimTransaction 消息领取和结果写入组件
     * @param rabbitMessageSender 向共享队列发送消息的客户端
     * @param batchSize 每轮最多领取的消息数
     * @param leaseSeconds 消息领取租约的秒数
     */
    public MessageDispatcher(MessageClaimTransaction messageClaimTransaction, RabbitMessageSender rabbitMessageSender,
                             @Value("${litescheduler.dispatch.batch-size}") int batchSize,
                             @Value("${litescheduler.dispatch.lease-seconds}") int leaseSeconds) {
        this.messageClaimTransaction = messageClaimTransaction;
        this.rabbitMessageSender = rabbitMessageSender;
        this.batchSize = batchSize;
        this.leaseSeconds = leaseSeconds;
    }

    /** 启动时检查批量参数和消息表，避免旧库反复领取失败。无入参，无返回值。 */
    @PostConstruct
    public void checkConfiguration() {
        if (batchSize <= 0 || leaseSeconds <= 0) {
            throw new IllegalArgumentException("消息分发的 batch-size 和 lease-seconds 必须大于 0");
        }
        messageClaimTransaction.checkSchema();
        rabbitMessageSender.checkConfiguration();
    }

    /** 每轮只领取一批，领取事务提交后再访问 RabbitMQ。无入参，无返回值。 */
    @Scheduled(fixedDelayString = "${litescheduler.dispatch.fixed-delay-ms}")
    public void dispatch() {
        long start = System.nanoTime();
        List<ClaimedMessage> messages = messageClaimTransaction.claim(batchSize, leaseSeconds);
        // 逐条发布和写回，单条异常保留租约，不影响后面的消息。
        for (ClaimedMessage message : messages) {
            if (System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(leaseSeconds)) {
                return;
            }
            try (TraceContext scope = TraceContext.open()) {
                MDC.put("executionId", Long.toString(message.executionId()));
                Optional<PublishFailure> failure = rabbitMessageSender.publish(message);
                if (failure.isPresent()) {
                    recordFailure(message, failure.get());
                } else {
                    messageClaimTransaction.markSent(message);
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException exception) {
                log.error("分发或写回异常，未完成的消息等待租约到期，messageId={}", message.messageId(), exception);
            }
        }
    }

    /**
     * 只对本轮成功记录的失败触发告警，避免过期结果重复计数或告警。无返回值。
     *
     * @param message 本轮领取的消息
     * @param failure 发布未成功的原因
     */
    private void recordFailure(ClaimedMessage message, PublishFailure failure) {
        long failureCount = message.failureCount() + 1;
        int delayMillis = failure.retryDelayMillis(failureCount);
        boolean recorded;
        try {
            recorded = messageClaimTransaction.markFailed(message, failure.reason(), delayMillis);
        } catch (DataAccessException exception) {
            log.error("消息发布失败且结果未能写回，messageId={}，executionId={}，attemptNo={}，发布原因={}",
                    message.messageId(), message.executionId(), message.attemptNo(), failure.reason(), exception);
            return;
        }
        if (recorded && failure.shouldAlert(failureCount)) {
            log.error("消息发布告警，messageId={}，executionId={}，attemptNo={}，连续失败次数={}，原因={}",
                    message.messageId(), message.executionId(), message.attemptNo(), failureCount, failure.reason());
        }
    }
}
