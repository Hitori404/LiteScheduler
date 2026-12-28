package com.xq.litescheduler.job.dto;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 创建计划的可写字段，编号、版本、分片和启用状态由服务端控制。
 *
 * @param jobName 原始名称，非空白，去首尾空白前最多 128 个码点
 * @param cronExpression 原始六段表达式，去首尾空白前最多 128 个码点
 */
@JsonDeserialize(using = JobRequestReader.Create.class)
public record JobCreateDTO(String jobName, String cronExpression) {
}
