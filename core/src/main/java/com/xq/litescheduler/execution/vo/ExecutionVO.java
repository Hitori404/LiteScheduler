package com.xq.litescheduler.execution.vo;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/**
 * 执行历史和单条执行详情共享的快照。
 *
 * @param executionId 正整数执行编号
 * @param jobId 所属计划编号
 * @param jobName 生成执行时的计划名称
 * @param scheduledTime 原计划触发时间，以 UTC 秒显示
 * @param status 当前执行状态
 * @param currentAttempt 当前尝试序号，从 1 开始
 * @param nextRetryTime 允许重试的 UTC 微秒时刻，无待重试任务时为空
 */
public record ExecutionVO(long executionId, long jobId, String jobName,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime scheduledTime,
                          String status, int currentAttempt,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime nextRetryTime) {
}
