package com.xq.admin.query.bo;

/**
 * 按计划时间和执行状态分组后的单行统计。
 *
 * @param slot 相对查询起点的桶序号，从 0 开始
 * @param status 执行状态
 * @param amount 该桶内此状态的执行数
 */
public record StatusCount(
        int slot,
        String status,
        long amount
) {
}
