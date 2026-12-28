package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.executor.JobExecution;
import com.xq.litescheduler.job.JobDefinition;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.messaging.AttemptOutbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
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
public class JobClaimTransaction {

    private final JdbcClient jdbcClient;
    private final ClusterLeases leases;
    private final AttemptOutbox outbox;

    /**
     * 设置同一事务中使用的 JDBC 客户端。
     *
     * @param jdbcClient 写入计划、执行和消息的客户端
     * @param leases 本进程的分片授权
     * @param outbox 初次尝试的消息写入器
     */
    public JobClaimTransaction(JdbcClient jdbcClient, ClusterLeases leases, AttemptOutbox outbox) {
        this.outbox = outbox;
        this.jdbcClient = jdbcClient;
        this.leases = leases;
    }

    /**
     * 条件更新成功后保存原计划的执行信息和首条待发消息。任一写入失败均回滚。
     *
     * @param scheduledJob 本次查询的计划快照
     * @param nextFireTime 下一次触发时间，按 UTC 表示
     * @return 本次执行信息，计划已改变、已停用或时间不匹配时返回 {@code Optional.empty()}
     */
    @Transactional
    public Optional<JobExecution> Claim(ScheduledJob scheduledJob, LocalDateTime nextFireTime) {
        if (!leases.LockValid(scheduledJob.shardLease())) {
            return Optional.empty();
        }
        int shardId = scheduledJob.shardLease().shardId();
        JobDefinition jobDefinition = scheduledJob.jobDefinition();
        LocalDateTime scheduledTime = LocalDateTime.ofInstant(scheduledJob.nextFireTime(), ZoneOffset.UTC);
        int updatedRows = jdbcClient.sql("""
                UPDATE scheduler_job
                SET next_fire_time = :nextFireTime, version = version + 1
                WHERE shard_id = :shardId AND job_id = :jobId AND enabled = TRUE AND version = :version
                  AND next_fire_time = :scheduledTime AND next_fire_time <= UTC_TIMESTAMP()
                  AND :nextFireTime > UTC_TIMESTAMP()
                """)
                .param("nextFireTime", nextFireTime)
                .param("jobId", jobDefinition.jobId())
                .param("shardId", shardId)
                .param("version", scheduledJob.version())
                .param("scheduledTime", scheduledTime)
                .update();
        if (updatedRows == 0) {
            return Optional.empty();
        }

        enqueue(jobDefinition.jobId(), scheduledTime, null);
        return Optional.of(new JobExecution(jobDefinition.jobId(), jobDefinition.jobName(),
                scheduledJob.nextFireTime()));
    }

    /** 调用者已锁定计划并核对请求编号。立即执行与首条消息在同一事务内创建。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public long runNow(long jobId, String requestId) {
        return enqueue(jobId, null, requestId);
    }

    // 两种触发共用一段快照写入。只读本事务已锁定的计划，后续重试不再读取计划配置。
    private long enqueue(long jobId, LocalDateTime scheduledTime, String requestId) {
        GeneratedKeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO job_execution (job_id, job_name, scheduled_time, manual_request_id, status,
                        current_attempt, shard_id, created_at, resource_id, program_arguments, timeout_seconds, max_attempts)
                SELECT job_id, job_name, ?, ?, 'WAITING', 1, shard_id, UTC_TIMESTAMP(6), resource_id,
                       program_arguments, timeout_seconds, max_attempts
                FROM scheduler_job WHERE job_id = ?
                """)
                .params(scheduledTime, requestId, jobId)
                .update(keyHolder);
        Number executionId = keyHolder.getKey();
        if (executionId == null) {
            throw new IllegalStateException("MySQL 未返回本次执行编号");
        }
        outbox.Enqueue(executionId.longValue(), 1);
        return executionId.longValue();
    }
}
