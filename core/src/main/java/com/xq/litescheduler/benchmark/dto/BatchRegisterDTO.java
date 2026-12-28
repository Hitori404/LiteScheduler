package com.xq.litescheduler.benchmark.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import tools.jackson.databind.JsonNode;

/**
 * 内部批次登记输入。字段错误在校验管理凭据之后统一处理。
 *
 * @param runId 运行编号，须为标准 UUID
 * @param count 计划数，1 至 500，非整型或溢出时为空
 * @param cronExpression 去除首尾空白的六段表达式
 * @param fieldCount 原始字段数量，用于拒绝额外字段
 */
public record BatchRegisterDTO(String runId, Integer count, String cronExpression, int fieldCount) {
    /** 严格区分 JSON 整数、字符串和小数，解析时不提前泄露校验结果。 */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static BatchRegisterDTO parse(JsonNode body) {
        JsonNode size = body.path("count");
        Integer count = size.isIntegralNumber() && size.canConvertToInt() ? size.intValue() : null;
        return new BatchRegisterDTO(body.path("runId").asString(""), count,
                body.path("cronExpression").asString("").strip(), body.size());
    }
}
