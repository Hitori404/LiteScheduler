package com.xq.admin.query.dto;

import java.time.Instant;
import java.util.List;

/**
 * 执行记录查询条件。执行时间使用左闭右开区间。
 *
 * @param jobId 精确计划编号，可空
 * @param executionId 精确执行编号，可空
 * @param status 允许的执行状态，空表示不限
 * @param executorId 至少一个尝试所属的执行器，可空
 * @param from 最早计划时刻，可空
 * @param to 截止计划时刻，可空
 * @param includeBenchmarks 是否包含压测执行，默认否
 * @param batchId 压测批次编号，可空
 * @param page 页码，从 1 开始，默认 1
 * @param size 每页 1 至 100 条，默认 20
 */
public record ExecutionQueryDTO(
        Long jobId,
        Long executionId,
        List<String> status,
        String executorId,
        Instant from,
        Instant to,
        Boolean includeBenchmarks,
        String batchId,
        Integer page,
        Integer size
) {
    /** 将未指定或空白的可选配置恢复为原接口的默认值。 */
    public ExecutionQueryDTO {
        if (includeBenchmarks == null) {
            includeBenchmarks = false;
        }
        if (page == null) {
            page = 1;
        }
        if (size == null) {
            size = 20;
        }
    }
}
