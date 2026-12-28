package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.executor.JobExecution;
import com.xq.litescheduler.job.JobDefinition;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.messaging.AttemptOutbox;
import com.xq.litescheduler.scheduler.bo.PendingExecution;
import com.xq.litescheduler.scheduler.mapper.SchedulerMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/**
 * 把一条计划的推进、执行记录和待发消息放在同一个 MySQL 事务中。
 */
@Component
@RequiredArgsConstructor
public class JobClaimTransaction {

    private final SchedulerMapper mapper;
    private final ClusterLeases leases;
    private final AttemptOutbox outbox;

    /**
     * 条件更新成功后保存原计划的执行信息和首条待发消息。任一写入失败均回滚。
     *
     * @param scheduledJob 本次查询的计划快照
     * @param nextFireTime 下一次触发时间，按 UTC 表示
     * @return 本次执行信息，计划已改变、已停用或时间不匹配时返回 {@code Optional.empty()}
     */
    @Transactional(rollbackFor = Exception.class)
    public Optional<JobExecution> claim(ScheduledJob scheduledJob, LocalDateTime nextFireTime) {
        if (!leases.lockValid(scheduledJob.shardLease())) {
            return Optional.empty();
        }
        int shardId = scheduledJob.shardLease().shardId();
        JobDefinition jobDefinition = scheduledJob.jobDefinition();
        LocalDateTime scheduledTime = LocalDateTime.ofInstant(scheduledJob.nextFireTime(), ZoneOffset.UTC);
        int updatedRows = mapper.advance(scheduledJob, scheduledTime, nextFireTime);
        if (updatedRows == 0) {
            return Optional.empty();
        }

        PendingExecution execution = new PendingExecution(jobDefinition, scheduledTime, shardId);
        mapper.insertExecution(execution);
        Long executionId = execution.getExecutionId();
        if (executionId == null) {
            throw new IllegalStateException("MySQL 未返回本次执行编号");
        }
        outbox.enqueue(executionId, 1);
        return Optional.of(new JobExecution(jobDefinition.jobId(), jobDefinition.jobName(),
                scheduledJob.nextFireTime()));
    }
}
