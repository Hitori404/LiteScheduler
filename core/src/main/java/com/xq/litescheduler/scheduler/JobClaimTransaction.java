package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.executor.JobExecution;
import com.xq.litescheduler.job.JobDefinition;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.messaging.AttemptOutbox;
import com.xq.litescheduler.scheduler.bo.PendingExecution;
import com.xq.litescheduler.scheduler.mapper.SchedulerMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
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
        JobDefinition jobDefinition = scheduledJob.jobDefinition();
        LocalDateTime scheduledTime = LocalDateTime.ofInstant(scheduledJob.nextFireTime(), ZoneOffset.UTC);
        int updatedRows = mapper.advance(scheduledJob, scheduledTime, nextFireTime);
        if (updatedRows == 0) {
            return Optional.empty();
        }

        enqueue(jobDefinition.jobId(), scheduledTime, null);
        return Optional.of(new JobExecution(jobDefinition.jobId(), jobDefinition.jobName(),
                scheduledJob.nextFireTime()));
    }

    /** 调用方已锁定计划并核对请求编号。返回立即执行的编号，执行记录与首条消息随调用方事务提交。 */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public long runNow(long jobId, String requestId) {
        return enqueue(jobId, null, requestId);
    }

    /** 两种触发均从已锁定的计划复制执行参数，重试时不再读取可能变化的计划。 */
    private long enqueue(long jobId, LocalDateTime scheduledTime, String requestId) {
        PendingExecution execution = new PendingExecution(jobId, scheduledTime, requestId);
        mapper.insertExecution(execution);
        Long executionId = execution.getExecutionId();
        if (executionId == null) {
            throw new IllegalStateException("MySQL 未返回本次执行编号");
        }
        outbox.enqueue(executionId, 1);
        return executionId;
    }
}
