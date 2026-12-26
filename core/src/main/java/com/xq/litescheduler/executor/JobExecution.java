package com.xq.litescheduler.executor;

import java.time.Instant;

/**
 * 记录一次抢占成功后交给执行器的任务信息。
 *
 * @param jobId 任务编号
 * @param jobName 任务名称
 * @param scheduledTime 本次任务原定的触发时间，按 UTC 记录，精确到秒
 */
public record JobExecution(long jobId, String jobName, Instant scheduledTime) {
}
