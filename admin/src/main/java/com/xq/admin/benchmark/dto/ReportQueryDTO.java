package com.xq.admin.benchmark.dto;

import java.time.Instant;

/**
 * 按启动时间和结果过滤压测报告，时间范围左闭右开。
 *
 * @param mode 压测模式，空值表示全部
 * @param ok 对账结果，空值表示全部
 * @param from 最早启动时刻，可空
 * @param to 启动时刻上界，可空
 * @param page 从 1 开始的页码，默认 1
 * @param size 每页 1 到 100 条，默认 20
 */
public record ReportQueryDTO(String mode, Boolean ok, Instant from, Instant to, Integer page, Integer size) {
    /** 保留原列表的默认页码和每页条数。 */
    public ReportQueryDTO {
        page = page == null ? 1 : page;
        size = size == null ? 20 : size;
    }
}
