package com.xq.litescheduler.api;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonRawValue;

import java.time.LocalDateTime;

/** 触发当时的任务快照和当前执行状态。计划时间与允许重试的时间均按 UTC 输出。 */
public record ExecutionView(long executionId, long jobId, String jobName,
                            @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime scheduledTime,
                            String status, int currentAttempt,
                            @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime nextRetryTime,
                            @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime triggeredAt,
                            String resourceId, @JsonProperty("arguments") @JsonRawValue String programArguments,
                            Integer timeoutSeconds, int maxAttempts) {
    @JsonProperty
    public String triggerType() {
        return scheduledTime == null ? "MANUAL" : "SCHEDULED";
    }

    @JsonProperty
    public String executionMode() {
        return resourceId == null ? "SIMULATED" : "PYTHON";
    }
}
