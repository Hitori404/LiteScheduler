package com.xq.litescheduler.messaging;

import com.rabbitmq.client.Channel;
import com.xq.litescheduler.messaging.mapper.BenchmarkDeliveryMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;

/** 同一消息的每次重发都需要独立的消费确认。结果不明时保留明细。 */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(name = "litescheduler.console.enabled", havingValue = "true")
public class BenchmarkDelivery {
    private static final String DELIVERY_HEADER = "x-benchmark-delivery";
    private final BenchmarkDeliveryMapper mapper;

    /** 在发布前核实消息领取凭证，仅对压测记录追加投递并写入消息头。 */
    @Transactional(rollbackFor = Exception.class)
    public void beforePublish(ClaimedMessage claim, Message outgoing) {
        boolean tracked = mapper.lockClaim(claim)
                .orElseThrow(() -> new IllegalStateException("消息领取凭证已失效"));
        if (tracked) {
            mapper.recordDelivery(claim);
            outgoing.getMessageProperties().setHeader(DELIVERY_HEADER, claim.claimToken());
        }
    }

    /** 在原通道通过同步调用核实消费确认后登记结果。通道不可用时抛出 IOException。 */
    public void afterAck(long messageId, Message delivery, Channel channel) throws IOException {
        String token = delivery.getMessageProperties().getHeader(DELIVERY_HEADER);
        if (token == null) {
            return;
        }
        // basicAck 本身是单向指令。在同一通道等同步 RPC 成功，才将本次投递标记为已确认。
        channel.basicQos(1);
        try {
            mapper.markAcknowledged(messageId, token);
        } catch (DataAccessException ex) {
            log.warn("消费确认记录失败，保留压测明细，messageId={}", messageId);
        }
    }
}
