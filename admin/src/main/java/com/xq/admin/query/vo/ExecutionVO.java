package com.xq.admin.query.vo;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/**
 * 执行列表和详情共享的执行快照。
 *
 * @param executionId 执行编号
 * @param jobId 所属计划编号
 * @param jobName 触发时保存的计划名称
 * @param scheduledTime UTC 计划触发时间，精确到秒
 * @param status 执行状态
 * @param currentAttempt 当前尝试编号，从 1 开始
 * @param nextRetryTime 下次允许重试的 UTC 微秒时间，无重试时为空
 * @param batchId 所属压测批次，普通计划为空
 * @param lastError 最近一次失败的原因，未失败时为空
 */
public record ExecutionVO(
        long executionId,
        long jobId,
        String jobName,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime scheduledTime,
        String status,
        int currentAttempt,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime nextRetryTime,
        String batchId,
        String lastError
) {
}
