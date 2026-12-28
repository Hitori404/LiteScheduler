package com.xq.litescheduler.messaging.mapper;

import com.xq.litescheduler.messaging.ClaimedMessage;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 按到期顺序领取待发消息，凭证与租约共同防止迟到回执覆盖新一轮领取。 */
@Mapper
public interface MessageClaimMapper {
    /** 仅校验待发消息表所需的列，不读取业务数据。 */
    void checkSchema();

    /** 按可领取时间和编号排序加锁，跳过其他实例持有的记录。 */
    List<ClaimedMessage> lockDue(@Param("batchSize") int batchSize);

    /** 为已锁定消息写入本轮独有的凭证和以秒为单位的租约。 */
    int claim(@Param("claim") ClaimedMessage claim, @Param("leaseSeconds") int leaseSeconds);

    /** 仅当前有效凭证可确认发布，返回更新行数。 */
    int markSent(@Param("claim") ClaimedMessage claim);

    /** 失败计数、微秒级延时重发和释放租约在同一条更新中完成。 */
    int markFailed(@Param("claim") ClaimedMessage claim, @Param("reason") String reason,
                   @Param("delayMicros") long delayMicros);
}
