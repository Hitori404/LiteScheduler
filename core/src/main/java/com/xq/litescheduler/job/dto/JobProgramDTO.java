package com.xq.litescheduler.job.dto;

import java.util.List;

/**
 * 计划可选的程序配置。外层字段为空代表旧客户端没有发送该字段，不覆盖原有配置。
 *
 * @param executionMode 执行方式，SIMULATED 或 PYTHON
 * @param resourceId 脚本编号的十进制文本，允许从 JSON 整数读取
 * @param arguments 逐项传给进程的参数，允许空字符串，不做 shell 拆分
 * @param timeoutSeconds 程序超时时间，单位秒
 * @param maxAttempts 包含首次执行在内的尝试次数上限
 */
public record JobProgramDTO(Field<String> executionMode, Field<String> resourceId, Field<List<String>> arguments,
                            Field<Integer> timeoutSeconds, Field<Integer> maxAttempts) {
    /**
     * 显式提供的字段。类型错误或显式传入 null 时保留字段存在性，按业务顺序报告原有错误。
     *
     * @param value 严格按 JSON 类型读取的值，类型错误时为空
     * @param <T> 该字段的目标类型
     */
    public record Field<T>(T value) {
    }
}
