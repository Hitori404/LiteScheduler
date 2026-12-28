package com.xq.litescheduler.job.dto;

import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 修改名称及触发规则，不能通过修改接口直接切换启停状态。
 *
 * @param jobName 原始名称，非空白，最多 128 个码点
 * @param cronExpression 原始六段表达式，最多 128 个码点
 * @param version 客户端读取的非负版本号，缺失或类型错误时为空
 * @param program 可选的程序执行配置，省略的字段沿用现有值
 */
@JsonDeserialize(using = JobRequestReader.Update.class)
public record JobUpdateDTO(String jobName, String cronExpression, Long version, JobProgramDTO program) {
}
