package com.xq.admin.query.dto;

import java.time.Instant;
import java.util.List;

/**
 * 待发消息查询条件。创建时间使用左闭右开区间。
 *
 * @param messageId 精确消息编号，可空
 * @param executionId 精确执行编号，可空
 * @param attemptNo 尝试编号，从 1 开始，可空
 * @param status 允许的消息状态，空表示不限
 * @param from 最早创建时刻，可空
 * @param to 截止创建时刻，可空
 * @param includeBenchmarks 是否包含压测消息，默认是
 * @param batchId 压测批次编号，可空
 * @param page 页码，从 1 开始，默认 1
 * @param size 每页 1 至 100 条，默认 20
 */
public record MessageQueryDTO(
        Long messageId,
        Long executionId,
        Long attemptNo,
        List<String> status,
        Instant from,
        Instant to,
        Boolean includeBenchmarks,
        String batchId,
        Integer page,
        Integer size
) {
    /** 将未指定或空白的可选配置恢复为原接口的默认值。 */
    public MessageQueryDTO {
        if (includeBenchmarks == null) {
            includeBenchmarks = true;
        }
        if (page == null) {
            page = 1;
        }
        if (size == null) {
            size = 20;
        }
    }
}
