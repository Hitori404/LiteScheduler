package com.xq.litescheduler.scheduler.convert;

import com.xq.litescheduler.job.JobDefinition;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.scheduler.ScheduledJob;
import com.xq.litescheduler.scheduler.bo.DueJob;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** 将数据库中的 UTC 快照与本次扫描使用的分片任期绑定。 */
@Mapper(componentModel = "spring")
public interface ScheduledJobConverter {
    /** 保留扫描时的授权，避免后续提交误用新的分片任期。 */
    @Mapping(target = "jobDefinition", source = "row")
    ScheduledJob toScheduledJob(DueJob row, ShardLease shardLease);

    /** 从到期记录还原抢占和执行所需的计划定义。 */
    JobDefinition toJobDefinition(DueJob row);

    /** 数据库存储 UTC 时间，无需通过 JVM 默认时区转换。 */
    default Instant toInstant(LocalDateTime value) {
        return value.toInstant(ZoneOffset.UTC);
    }
}
