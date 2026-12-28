package com.xq.admin.query.vo;

import java.time.Instant;
import java.util.Map;

/**
 * 概览中单个左闭右开的时间桶。
 *
 * @param from 桶起点
 * @param to 桶终点，末桶可短于指定粒度
 * @param statusCounts 各执行状态的数量，无数据的状态为零
 */
public record BucketVO(
        Instant from,
        Instant to,
        Map<String, Long> statusCounts
) {
}
