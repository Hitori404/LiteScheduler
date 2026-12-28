package com.xq.litescheduler.api;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonRawValue;

import java.time.LocalDateTime;

/** 返回任务编号、名称、六段规则、启停状态、UTC 下次触发点和供下次写入校验的版本。 */
public record JobView(long jobId, String jobName, String cronExpression, boolean enabled,
                      @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime nextFireTime,
                      long version, String resourceId,
                      @JsonProperty("arguments") @JsonRawValue String programArguments,
                      Integer timeoutSeconds, int maxAttempts) {
    @JsonProperty
    public String executionMode() {
        return resourceId == null ? "SIMULATED" : "PYTHON";
    }

    RunSettings settings() {
        return new RunSettings(resourceId, programArguments, timeoutSeconds, maxAttempts);
    }
}
