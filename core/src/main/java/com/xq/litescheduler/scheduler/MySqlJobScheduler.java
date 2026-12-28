package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.common.TraceContext;
import org.slf4j.MDC;

import com.xq.litescheduler.executor.JobExecution;
import com.xq.litescheduler.job.ScheduleTime;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.scheduler.bo.DueJob;
import com.xq.litescheduler.scheduler.convert.ScheduledJobConverter;
import com.xq.litescheduler.scheduler.mapper.SchedulerMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 按 MySQL 时间分页扫描到期计划，用上海时间解释 Cron，逐条提交调度事务。
 */
@Component
@Slf4j
public class MySqlJobScheduler {

    private final ClusterLeases leases;
    private final ScheduleTime scheduleTime;

    private final SchedulerMapper mapper;
    private final ScheduledJobConverter converter;
    private final JobClaimTransaction jobClaimTransaction;
    private final int batchSize;

    /**
     * 设置计划查询和抢占依赖。
     *
     * @param mapper 读取到期计划并核对表结构
     * @param converter 将计划时间和分片授权转换为可抢占的快照
     * @param jobClaimTransaction 单条计划的事务写入器
     * @param leases 当前节点可处理的分片
     * @param scheduleTime 上海 Cron 和数据库时钟
     * @param batchSize 每页最多读取的计划数
     */
    public MySqlJobScheduler(SchedulerMapper mapper, ScheduledJobConverter converter,
                             JobClaimTransaction jobClaimTransaction, ClusterLeases leases, ScheduleTime scheduleTime,
                             @Value("${litescheduler.scheduler.batch-size}") int batchSize) {
        this.leases = leases;
        this.scheduleTime = scheduleTime;
        this.mapper = mapper;
        this.converter = converter;
        this.jobClaimTransaction = jobClaimTransaction;
        this.batchSize = batchSize;
    }

    /**
     * 启动时验证分页大小、数据库连接及调度所需的表和列。无入参，无返回值。
     */
    public void checkConfiguration() {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("litescheduler.scheduler.batch-size 必须大于 0");
        }
        mapper.checkJobColumns();
        mapper.checkExecutionColumns();
        mapper.checkOutboxColumns();
    }

    /**
     * 固定本轮截止时间，逐页处理到期计划。单条失败留到下一轮重试。无入参，无返回值。
     */
    @Scheduled(fixedDelayString = "${litescheduler.scheduler.fixed-delay-ms}")
    public void scanDueJobs() {
        LocalDateTime deadline = scheduleTime.now();
        // 分片之间独立翻页。没有授权时不读取计划。
        for (ShardLease shard : leases.owned()) {
            scanShard(shard, deadline);
        }
    }

    /** 只扫描给定分片任期内、指定 UTC 截止时间之前到期的计划。 */
    private void scanShard(ShardLease shard, LocalDateTime deadline) {
        ScheduledJob cursor = null;
        // 按本轮固定截止时间翻页，避免扫描过程中不断加入新到期的计划。
        while (true) {
            List<ScheduledJob> scheduledJobs = findDueJobs(shard, batchSize, deadline, cursor);
            // 每条计划单独提交，某条失败时继续处理同一页的其他任务。
            for (ScheduledJob scheduledJob : scheduledJobs) {
                try (TraceContext scope = TraceContext.open()) {
                    MDC.put("jobId", Long.toString(scheduledJob.jobDefinition().jobId()));
                    tryClaim(scheduledJob);
                } catch (IllegalArgumentException exception) {
                    log.warn("计划参数无效，jobId={}，原因={}",
                            scheduledJob.jobDefinition().jobId(), exception.getMessage());
                } catch (RuntimeException exception) {
                    log.error("调度失败，jobId={}，原计划时间={}",
                            scheduledJob.jobDefinition().jobId(), scheduledJob.nextFireTime(), exception);
                }
            }
            if (scheduledJobs.size() < batchSize) {
                return;
            }
            cursor = scheduledJobs.getLast();
        }
    }

    /**
     * 从已授权分片中读取一批快照，不推进计划。
     *
     * @param batchSize 最多读取的计划数，必须为正整数
     * @return 按分片、原计划时间和任务编号升序排列的快照
     */
    public List<ScheduledJob> findDueJobs(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize 必须大于 0");
        }
        LocalDateTime deadline = scheduleTime.now();
        List<ScheduledJob> jobs = new ArrayList<>();
        // 每个分片只补足本次请求尚未拿到的条数。
        for (ShardLease shard : leases.owned()) {
            jobs.addAll(findDueJobs(shard, batchSize - jobs.size(), deadline, null));
            if (jobs.size() == batchSize) {
                break;
            }
        }
        return jobs;
    }

    /**
     * 查询游标之后的一页，游标中的时间和编号取自更新前的计划。
     *
     * @param shard 扫描开始时的分片授权
     * @param batchSize 每页最多读取的计划数
     * @param deadline 本轮截止时间，按 UTC 表示
     * @param cursor 上一页最后一条计划，首页传 null
     * @return 本页的计划快照，没有匹配的计划时为空列表
     */
    private List<ScheduledJob> findDueJobs(ShardLease shard, int batchSize, LocalDateTime deadline, ScheduledJob cursor) {
        LocalDateTime cursorTime = null;
        Long cursorId = null;
        if (cursor != null) {
            cursorTime = LocalDateTime.ofInstant(cursor.nextFireTime(), ZoneOffset.UTC);
            cursorId = cursor.jobDefinition().jobId();
        }
        List<DueJob> rows = mapper.listDueJobs(shard, batchSize, deadline, cursorTime, cursorId);
        List<ScheduledJob> jobs = new ArrayList<>(rows.size());
        for (DueJob row : rows) {
            jobs.add(converter.toScheduledJob(row, shard));
        }
        return jobs;
    }

    /**
     * 从数据库当前时间开始计算下一次触发点，再用原版本和计划时间抢占本次执行。
     *
     * @param scheduledJob 未修改的计划快照
     * @return 提交成功时返回本次执行信息，未抢到时返回 {@code Optional.empty()}
     */
    public Optional<JobExecution> tryClaim(ScheduledJob scheduledJob) {
        LocalDateTime nextFireTime = scheduleTime.next(scheduledJob.jobDefinition().cronExpression());
        return jobClaimTransaction.claim(scheduledJob, nextFireTime);
    }
}
