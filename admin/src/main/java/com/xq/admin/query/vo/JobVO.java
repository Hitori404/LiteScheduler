package com.xq.admin.query.vo;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/**
 * 计划列表项。
 *
 * @param jobId 计划编号
 * @param jobName 计划名称
 * @param cronExpression 按上海时间计算的 Cron 表达式
 * @param enabled 是否启用
 * @param nextFireTime UTC 下次触发时间，精确到秒
 * @param version 用于乐观锁校验的版本
 * @param shardId 计划所在分片
 * @param batchId 所属压测批次，普通计划为空
 */
public record JobVO(
        long jobId,
        String jobName,
        String cronExpression,
        boolean enabled,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime nextFireTime,
        long version,
        int shardId,
        String batchId
) {
}
