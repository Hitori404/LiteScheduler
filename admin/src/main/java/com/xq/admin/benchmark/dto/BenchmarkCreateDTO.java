package com.xq.admin.benchmark.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 两种压测模式共用的请求。保留原始字段数，便于在核验项目后拒绝多余字段。
 *
 * @param mode cluster 表示当前集群，isolated 表示隔离环境
 * @param count 计划数，当前集群上限 500，隔离环境上限 10000
 * @param cronExpression 当前集群使用的六段 Cron
 * @param seconds 隔离环境的到期窗口秒数
 * @param rounds 隔离环境正式实验的轮数
 * @param timeout 隔离环境超时秒数
 * @param intervals 隔离环境的分发间隔，单位毫秒，保留请求顺序
 * @param fieldCount 原始字段数，不写入报告和检查点
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BenchmarkCreateDTO(String mode, Integer count, String cronExpression, Integer seconds,
                                 Integer rounds, Integer timeout, List<Integer> intervals, @JsonIgnore int fieldCount) {
    /**
     * 模式决定字段集合。禁止 Jackson 将浮点数和数字字符串隐式转成合法整数。
     * 非法整数先保留为空值，后续按原有顺序报告首个校验错误。
     *
     * @param body 原始请求或检查点中的参数
     * @return 尚未执行业务校验的压测参数
     */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static BenchmarkCreateDTO parse(JsonNode body) {
        String mode = body.path("mode").asString("");
        JsonNode delays = body.path("intervals");
        List<Integer> intervals = null;
        if (delays.isArray() && delays.size() <= 10) {
            intervals = new ArrayList<>(delays.size());
            for (JsonNode delay : delays) {
                intervals.add(integer(delay));
            }
        }
        String cron = "cluster".equals(mode) ? body.path("cronExpression").asString("").strip() : null;
        return new BenchmarkCreateDTO(mode, integer(body.path("count")), cron, integer(body.path("seconds")),
                integer(body.path("rounds")), integer(body.path("timeout")), intervals, body.size());
    }

    private static Integer integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : null;
    }
}
