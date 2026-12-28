package com.xq.litescheduler.execution.vo;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonRawValue;

import java.time.LocalDateTime;

/**
 * 执行历史和单条执行详情共享的快照。
 *
 * @param executionId 正整数执行编号
 * @param jobId 所属计划编号
 * @param jobName 生成执行时的计划名称
 * @param scheduledTime 原计划触发时间，以 UTC 秒显示，手动执行为空
 * @param status 当前执行状态
 * @param currentAttempt 当前尝试序号，从 1 开始
 * @param nextRetryTime 允许重试的 UTC 微秒时刻，无待重试任务时为空
 * @param triggeredAt 定时执行的计划时间或手动执行的创建时间，以 UTC 微秒显示
 * @param resourceId 冻结的脚本编号，按字符串传输，模拟执行为空
 * @param programArguments 冻结的参数数组，模拟执行为空
 * @param timeoutSeconds 冻结的程序超时秒数，模拟执行为空
 * @param maxAttempts 冻结的尝试次数上限，含首次
 */
public record ExecutionVO(long executionId, long jobId, String jobName,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime scheduledTime,
                          String status, int currentAttempt,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime nextRetryTime,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime triggeredAt,
                          String resourceId, @JsonProperty("arguments") @JsonRawValue String programArguments,
                          Integer timeoutSeconds, int maxAttempts) {
    /** 按是否存在原计划时间区分手动和定时触发。 */
    @JsonProperty
    public String triggerType() {
        return scheduledTime == null ? "MANUAL" : "SCHEDULED";
    }

    /** 返回触发时冻结的执行方式，不受后续计划修改影响。 */
    @JsonProperty
    public String executionMode() {
        return resourceId == null ? "SIMULATED" : "PYTHON";
    }
}
