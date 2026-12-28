package com.xq.litescheduler.messaging.mapper;

import com.xq.litescheduler.messaging.ClaimedMessage;
import java.util.Optional;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 维护每次压测投递的独立凭证与消费确认。 */
@Mapper
public interface BenchmarkDeliveryMapper {
    /** 仅锁定持有当前凭证的待发消息，返回是否属于压测。凭证失效时为空。 */
    Optional<Boolean> lockClaim(@Param("claim") ClaimedMessage claim);

    /** 发布前登记本轮投递，未确认的投递将阻止批次清理。 */
    int recordDelivery(@Param("claim") ClaimedMessage claim);

    /** 按消息和领取凭证幂等登记消费确认，避免覆盖其他投递。 */
    int markAcknowledged(@Param("messageId") long messageId, @Param("token") String token);
}
