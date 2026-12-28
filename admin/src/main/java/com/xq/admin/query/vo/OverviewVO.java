package com.xq.admin.query.vo;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 管理端同一数据库快照下的计划总量、等待重试数量和时间范围内的执行统计。
 *
 * @param sampledAt 概览采样时刻
 * @param from 统计起点，包含该时刻
 * @param to 统计终点，不包含该时刻
 * @param jobCount 不受时间范围限制的计划总数
 * @param retryWaiting 不受时间范围限制的当前重试等待数
 * @param statusCounts 时间范围内按执行状态统计的总数
 * @param buckets 按时间递增且补齐空桶的统计
 * @param recentExecutions 范围内最近的至多十条执行
 */
public record OverviewVO(
        Instant sampledAt,
        Instant from,
        Instant to,
        long jobCount,
        long retryWaiting,
        Map<String, Long> statusCounts,
        List<BucketVO> buckets,
        List<ExecutionVO> recentExecutions
) {
}
