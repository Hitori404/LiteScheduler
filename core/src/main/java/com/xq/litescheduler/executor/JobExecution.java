package com.xq.litescheduler.executor;

import java.time.Instant;
import java.util.UUID;

/**
 * 记录一次抢占成功后交给执行器的任务信息。
 *
 * @param jobId 任务编号
 * @param jobName 任务名称
 * @param scheduledTime 定时任务的原定触发时间或手动任务的受理时间，按 UTC 记录
 * @param resourceId 程序资源编号，模拟执行为空
 * @param programArguments 触发时固定的有序字符串数组
 * @param stageId 监督进程用于隔离本次输出的目录编号，不传给脚本
 */
public record JobExecution(long jobId, String jobName, Instant scheduledTime, Long resourceId, String programArguments,
                           UUID stageId) {
    public JobExecution(long jobId, String jobName, Instant scheduledTime, Long resourceId, String programArguments) {
        this(jobId, jobName, scheduledTime, resourceId, programArguments, null);
    }
    public JobExecution(long jobId, String jobName, Instant scheduledTime) {
        this(jobId, jobName, scheduledTime, null, null);
    }
}
