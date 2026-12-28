package com.xq.admin.query.dto;

import java.time.Instant;

/**
 * 控制台概览查询条件。未指定时间时统计当前上海自然日。
 *
 * @param from 统计起点，包含该时刻，可空
 * @param to 统计终点，不包含该时刻，可空
 * @param bucket 按 hour 或 minute 分桶，默认 hour
 * @param includeBenchmarks 是否包含压测计划，默认否
 */
public record OverviewQueryDTO(
        Instant from,
        Instant to,
        String bucket,
        Boolean includeBenchmarks
) {
    /** 将未指定或空白的可选配置恢复为原接口的默认值。 */
    public OverviewQueryDTO {
        if (includeBenchmarks == null) {
            includeBenchmarks = false;
        }
        if (bucket == null || bucket.isEmpty()) {
            bucket = "hour";
        }
    }
}
