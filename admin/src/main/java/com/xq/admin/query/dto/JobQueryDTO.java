package com.xq.admin.query.dto;

/**
 * 计划查询条件。默认剔除压测计划，指定批次时仅查询该批次。
 *
 * @param jobId 精确计划编号，可空
 * @param resourceId 计划引用的脚本编号，可空
 * @param keyword 计划名包含的文字，可空
 * @param enabled 启停条件，空表示不限
 * @param includeBenchmarks 是否包含压测计划，默认否
 * @param batchId 压测批次编号，可空
 * @param page 页码，从 1 开始，默认 1
 * @param size 每页 1 至 100 条，默认 20
 */
public record JobQueryDTO(
        Long jobId,
        Long resourceId,
        String keyword,
        Boolean enabled,
        Boolean includeBenchmarks,
        String batchId,
        Integer page,
        Integer size
) {
    /** 将未指定或空白的可选配置恢复为原接口的默认值。 */
    public JobQueryDTO {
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
