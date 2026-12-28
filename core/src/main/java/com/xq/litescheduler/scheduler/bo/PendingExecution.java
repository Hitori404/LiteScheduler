package com.xq.litescheduler.scheduler.bo;

import com.xq.litescheduler.job.JobDefinition;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** 原计划推进成功后写入的执行快照。主键由 MySQL 回填，用于同一事务中的首次消息投递。 */
@Getter
@RequiredArgsConstructor
public class PendingExecution {
    /** 写入前为空，插入成功后接收自增主键。 */
    @Setter
    private Long executionId;

    /** 推进前的计划编号、名称和触发规则。 */
    private final JobDefinition job;

    /** 本次计划触发时间，按 UTC 保存，精确到秒。 */
    private final LocalDateTime scheduledTime;

    /** 触发时持有授权的分片编号。 */
    private final int shardId;
}
