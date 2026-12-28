package com.xq.litescheduler.job.vo;

import com.fasterxml.jackson.annotation.JsonFormat;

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
 */
public record JobVO(long jobId, String jobName, String cronExpression, boolean enabled,
                    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime nextFireTime,
                    long version) {
}
