package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.job.JobDefinition;
import com.xq.litescheduler.leader.ShardLease;

import java.time.Instant;

/**
 * 保存从数据库读取的调度计划，供实例抢占时核对。
 *
 * @param jobDefinition 任务定义
 * @param nextFireTime 读取计划时的下一次触发时间，按 UTC 记录，精确到秒
 * @param version 读取计划时的版本号
 * @param shardLease 扫描时的分片授权，过期或交接后不能复用
 */
public record ScheduledJob(JobDefinition jobDefinition, Instant nextFireTime, long version, ShardLease shardLease) {
}
