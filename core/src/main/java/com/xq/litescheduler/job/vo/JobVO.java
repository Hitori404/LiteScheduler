package com.xq.litescheduler.job.vo;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonRawValue;

import java.time.LocalDateTime;

/**
 * 计划列表及详情共享的对外字段，不公开内部调度分片。
 *
 * @param jobId 正整数计划编号
 * @param jobName 计划名称
 * @param cronExpression 六段上海时间触发规则
 * @param enabled 是否启用
 * @param nextFireTime UTC 下次触发点，精确到秒
 * @param version 非负版本号，修改时须原样提供
 * @param resourceId 脚本编号，按字符串传输，模拟执行为空
 * @param programArguments 已校验的 JSON 参数数组，模拟执行为空
 * @param timeoutSeconds 超时秒数，模拟执行为空
 * @param maxAttempts 尝试次数上限，含首次
 */
public record JobVO(long jobId, String jobName, String cronExpression, boolean enabled,
                    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime nextFireTime,
                    long version, String resourceId,
                    @JsonProperty("arguments") @JsonRawValue String programArguments,
                    Integer timeoutSeconds, int maxAttempts) {
    /** 根据计划当前的脚本绑定返回执行方式。 */
    @JsonProperty
    public String executionMode() {
        return resourceId == null ? "SIMULATED" : "PYTHON";
    }
}
