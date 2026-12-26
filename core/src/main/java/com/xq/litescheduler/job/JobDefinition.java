package com.xq.litescheduler.job;

/**
 * 记录任务的身份和触发规则。
 *
 * @param jobId 任务编号
 * @param jobName 任务名称
 * @param cronExpression 按 Asia/Shanghai 时区计算的 Spring 六段 Cron 表达式
 */
public record JobDefinition(long jobId, String jobName, String cronExpression) {
}
