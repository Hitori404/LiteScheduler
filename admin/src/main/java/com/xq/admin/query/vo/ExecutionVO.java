package com.xq.admin.query.vo;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonRawValue;

import java.time.LocalDateTime;

/**
 * 执行列表和详情共享的执行快照。
 *
 * @param executionId 执行编号
 * @param jobId 所属计划编号
 * @param jobName 触发时保存的计划名称
 * @param scheduledTime UTC 计划触发时间，精确到秒，手动执行时为空
 * @param status 执行状态
 * @param currentAttempt 当前尝试编号，从 1 开始
 * @param nextRetryTime 下次允许重试的 UTC 微秒时间，无重试时为空
 * @param batchId 所属压测批次，普通计划为空
 * @param lastError 最近一次失败的原因，未失败时为空
 * @param triggeredAt UTC 实际触发时刻，手动执行时为受理时间
 * @param resourceId 脚本资源长整型编号，按字符串输出，模拟执行时为空
 * @param programArguments 数据库 JSON 列中的原始参数数组，模拟执行时为空
 * @param timeoutSeconds 程序超时秒数，模拟执行时为空
 * @param maxAttempts 含首次执行的尝试上限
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
        String lastError,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime triggeredAt,
        String resourceId,
        @JsonProperty("arguments") @JsonRawValue String programArguments,
        Integer timeoutSeconds,
        int maxAttempts
) {
    /** 由快照中的资源编号区分脚本和模拟执行。 */
    @JsonProperty
    public String executionMode() {
        return resourceId == null ? "SIMULATED" : "PYTHON";
    }

    /** 手动执行没有原定计划时间，页面按受理时间展示。 */
    @JsonProperty
    public String triggerType() {
        return scheduledTime == null ? "MANUAL" : "SCHEDULED";
    }
}
