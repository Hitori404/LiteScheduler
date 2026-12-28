package com.xq.admin.query.vo;

import java.util.List;

/**
 * 控制台使用的页码分页结果。
 *
 * @param items 当前页的数据
 * @param total 筛选后、分页前的总条数
 * @param page 从 1 开始的当前页码
 * @param size 每页的最大条数
 * @param <T> 当前页面展示的记录类型
 */
public record PageVO<T>(
        List<T> items,
        long total,
        int page,
        int size
) {
}
