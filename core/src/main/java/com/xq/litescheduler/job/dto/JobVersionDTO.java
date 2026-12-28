package com.xq.litescheduler.job.dto;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 暂停和恢复请求仅允许指定预期版本。
 *
 * @param version 非负整数版本号，缺失或类型错误时为空
 */
@JsonDeserialize(using = JobRequestReader.Version.class)
public record JobVersionDTO(Long version) {
}
