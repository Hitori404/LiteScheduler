package com.xq.litescheduler.job.vo;

/**
 * 手动执行受理结果，重复请求返回同一执行编号。
 *
 * @param executionId 以字符串传输的正整数执行编号，避免浏览器丢失精度
 */
public record JobRunVO(String executionId) {
}
