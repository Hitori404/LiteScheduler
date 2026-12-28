package com.xq.litescheduler.job.dto;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 单次手动执行请求，重复提交应使用相同请求标识。
 *
 * @param requestId 标准 UUID 字符串
 * @param versionProvided 是否提供版本字段，显式 null 不等同于省略
 * @param version 用户确认时的版本，未提供或无效时为空
 */
@JsonDeserialize(using = JobRequestReader.Run.class)
public record JobRunDTO(String requestId, boolean versionProvided, Long version) {
}
