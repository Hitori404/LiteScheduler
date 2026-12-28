package com.xq.litescheduler.scheduler.bo;

import java.time.LocalDateTime;

/**
 * 扫描分片返回的到期计划，时间来自数据库的 UTC 日期时间列。
 *
 * @param jobId 计划编号
 * @param jobName 扫描时的计划名称
 * @param cronExpression 上海时间六段 Cron 表达式
 * @param nextFireTime 本次到期时间，精确到秒
 * @param version 抢占时需要匹配的版本
 */
public record DueJob(long jobId, String jobName, String cronExpression, LocalDateTime nextFireTime, long version) {
}
