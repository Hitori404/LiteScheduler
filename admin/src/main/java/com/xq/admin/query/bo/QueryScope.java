package com.xq.admin.query.bo;

import java.time.LocalDateTime;

/**
 * 跨列表、计数和概览复用的筛选范围，对应数据库 UTC 时间。
 *
 * @param includeBenchmarks 未指定批次时是否包含压测记录
 * @param batchId 指定批次编号，可空
 * @param from 含起始时间，可空
 * @param to 不含截止时间，可空
 */
public record QueryScope(
        boolean includeBenchmarks,
        String batchId,
        LocalDateTime from,
        LocalDateTime to
) {
}
