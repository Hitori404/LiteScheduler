package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.executor.JobExecution;
import com.xq.litescheduler.job.JobDefinition;
import com.xq.litescheduler.job.ScheduleTime;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 按 MySQL 时间分页扫描到期计划，用上海时间解释 Cron，逐条提交调度事务。
 */
@Component
public class MySqlJobScheduler {

    private static final Logger logger = LoggerFactory.getLogger(MySqlJobScheduler.class);
    private final ClusterLeases leases;
    private final ScheduleTime scheduleTime;

    private final JdbcClient jdbcClient;
    private final JobClaimTransaction jobClaimTransaction;
    private final int batchSize;

    /**
     * 设置计划查询和抢占依赖。
     *
     * @param jdbcClient 读取数据库时间和计划的 JDBC 客户端
     * @param jobClaimTransaction 单条计划的事务写入器
     * @param leases 当前节点可处理的分片
     * @param scheduleTime 上海 Cron 和数据库时钟
     * @param batchSize 每页最多读取的计划数
     */
    public MySqlJobScheduler(JdbcClient jdbcClient, JobClaimTransaction jobClaimTransaction,
                             ClusterLeases leases, ScheduleTime scheduleTime,
                             @Value("${litescheduler.scheduler.batch-size}") int batchSize) {
        this.leases = leases;
        this.scheduleTime = scheduleTime;
        this.jdbcClient = jdbcClient;
        this.jobClaimTransaction = jobClaimTransaction;
        this.batchSize = batchSize;
    }

    /**
     * 启动时验证分页大小、数据库连接及调度所需的表和列。无入参，无返回值。
     */
    public void CheckConfiguration() {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("litescheduler.scheduler.batch-size 必须大于 0");
        }
        jdbcClient.sql("""
                SELECT job_id, job_name, cron_expression, next_fire_time, enabled, version, shard_id
                FROM scheduler_job LIMIT 0
                """).query().listOfRows();
        jdbcClient.sql("""
                SELECT execution_id, job_id, job_name, scheduled_time, status, current_attempt, created_at, shard_id, next_retry_time
                FROM job_execution LIMIT 0
                """).query().listOfRows();
        jdbcClient.sql("""
                SELECT message_id, execution_id, attempt_no, status, created_at
                FROM job_outbox LIMIT 0
                """).query().listOfRows();
    }

    /**
     * 固定本轮截止时间，逐页处理到期计划。单条失败留到下一轮重试。无入参，无返回值。
     */
    @Scheduled(fixedDelayString = "${litescheduler.scheduler.fixed-delay-ms}")
    public void ScanDueJobs() {
        LocalDateTime deadline = scheduleTime.Now();
        // 分片之间独立翻页。没有授权时不读取计划。
        for (ShardLease shard : leases.Owned()) {
            ScanShard(shard, deadline);
        }
    }

    /** 只扫描给定分片任期内、指定 UTC 截止时间之前到期的计划。 */
    private void ScanShard(ShardLease shard, LocalDateTime deadline) {
        ScheduledJob cursor = null;
        // 按本轮固定截止时间翻页，避免扫描过程中不断加入新到期的计划。
        while (true) {
            List<ScheduledJob> scheduledJobs = FindDueJobs(shard, batchSize, deadline, cursor);
            // 每条计划单独提交，某条失败时继续处理同一页的其他任务。
            for (ScheduledJob scheduledJob : scheduledJobs) {
                try {
                    TryClaim(scheduledJob);
                } catch (IllegalArgumentException exception) {
                    logger.warn("计划参数无效，jobId={}，原因={}",
                            scheduledJob.jobDefinition().jobId(), exception.getMessage());
                } catch (RuntimeException exception) {
                    logger.error("调度失败，jobId={}，原计划时间={}",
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
    public List<ScheduledJob> FindDueJobs(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize 必须大于 0");
        }
        LocalDateTime deadline = scheduleTime.Now();
        List<ScheduledJob> jobs = new ArrayList<>();
        // 每个分片只补足本次请求尚未拿到的条数。
        for (ShardLease shard : leases.Owned()) {
            jobs.addAll(FindDueJobs(shard, batchSize - jobs.size(), deadline, null));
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
    private List<ScheduledJob> FindDueJobs(ShardLease shard, int batchSize, LocalDateTime deadline, ScheduledJob cursor) {
        String sql = """
                SELECT job_id, job_name, cron_expression, next_fire_time, version
                FROM scheduler_job
                WHERE shard_id = :shardId AND enabled = TRUE AND next_fire_time <= :deadline
                  AND EXISTS (SELECT 1 FROM scheduler_shard WHERE shard_id = :shardId
                              AND owner_id = :owner AND epoch = :epoch AND NOT handing_over
                              AND lease_until > UTC_TIMESTAMP(6))
                """;
        if (cursor != null) {
            sql += """
                    AND (next_fire_time > :cursorTime
                         OR (next_fire_time = :cursorTime AND job_id > :cursorId))
                    """;
        }
        sql += "ORDER BY next_fire_time, job_id LIMIT :batchSize";
        JdbcClient.StatementSpec query = jdbcClient.sql(sql)
                .param("shardId", shard.shardId())
                .param("owner", shard.ownerId())
                .param("epoch", shard.epoch())
                .param("deadline", deadline)
                .param("batchSize", batchSize);
        if (cursor != null) {
            query.param("cursorTime", LocalDateTime.ofInstant(cursor.nextFireTime(), ZoneOffset.UTC));
            query.param("cursorId", cursor.jobDefinition().jobId());
        }
        return query.query(new RowMapper<ScheduledJob>() {
            /**
             * 将 MySQL 的 UTC 日期时间和任务字段还原为计划快照。
             *
             * @param resultSet 当前计划所在的数据行
             * @param rowNumber 当前行号
             * @return 当前计划的快照
             */
            @Override
            public ScheduledJob mapRow(ResultSet resultSet, int rowNumber) throws SQLException {
                JobDefinition jobDefinition = new JobDefinition(resultSet.getLong("job_id"),
                        resultSet.getString("job_name"), resultSet.getString("cron_expression"));
                LocalDateTime nextFireTime = resultSet.getObject("next_fire_time", LocalDateTime.class);
                return new ScheduledJob(jobDefinition, nextFireTime.toInstant(ZoneOffset.UTC),
                        resultSet.getLong("version"), shard);
            }
        }).list();
    }

    /**
     * 从数据库当前时间开始计算下一次触发点，再用原版本和计划时间抢占本次执行。
     *
     * @param scheduledJob 未修改的计划快照
     * @return 提交成功时返回本次执行信息，未抢到时返回 {@code Optional.empty()}
     */
    public Optional<JobExecution> TryClaim(ScheduledJob scheduledJob) {
        LocalDateTime nextFireTime = scheduleTime.Next(scheduledJob.jobDefinition().cronExpression());
        return jobClaimTransaction.Claim(scheduledJob, nextFireTime);
    }
}
