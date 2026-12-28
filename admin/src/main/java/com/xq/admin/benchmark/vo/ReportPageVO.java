package com.xq.admin.benchmark.vo;

import java.util.List;
import java.util.Map;

/**
 * 压测报告分页结果。
 *
 * @param page 当前页，从 1 开始
 * @param size 每页条数
 * @param items 当前页的报告，保留各版本实验脚本的动态指标，省略逐轮明细
 * @param total 符合过滤条件的报告总数
 */
public record ReportPageVO(int page, int size, List<Map<String, Object>> items, int total) {
}
