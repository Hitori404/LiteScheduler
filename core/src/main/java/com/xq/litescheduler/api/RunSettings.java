package com.xq.litescheduler.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;

/** 只有显式选择模拟执行才可解除原程序绑定。省略配置的旧客户端仅修改计划本身。 */
record RunSettings(String resourceId, String arguments, Integer timeoutSeconds, int maxAttempts) {
    static final RunSettings SIMULATED = new RunSettings(null, null, null, 3);

    static RunSettings from(JsonNode request, RunSettings previous) {
        String mode = previous.resourceId == null ? "SIMULATED" : "PYTHON";
        if (request.has("executionMode")) {
            if (!request.get("executionMode").isString()) throw invalid("执行方式必须为 SIMULATED 或 PYTHON");
            mode = request.get("executionMode").asString();
        }
        if ("SIMULATED".equals(mode)) {
            if (request.has("arguments") || request.has("resourceId")
                    || request.has("timeoutSeconds") || request.has("maxAttempts")) {
                throw invalid("请先选择程序执行");
            }
            return SIMULATED;
        }
        if (!"PYTHON".equals(mode)) throw invalid("未知执行方式");
        String id = previous.resourceId;
        if (request.has("resourceId")) {
            var value = request.get("resourceId");
            if (!value.isString() && !value.isIntegralNumber()) throw invalid("资源编号无效");
            id = value.asString();
        }
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) throw invalid("请选择可用脚本");
        try {
            Long.parseLong(id);
        } catch (NumberFormatException e) {
            throw invalid("资源编号超出范围");
        }
        String arguments = previous.arguments == null ? "[]" : previous.arguments;
        if (request.has("arguments")) {
            var values = request.get("arguments");
            if (!values.isArray()) throw invalid("程序参数必须是字符串数组");
            for (var item : values) {
                if (!item.isString() || item.asString().indexOf(0) >= 0
                        || !StandardCharsets.UTF_8.newEncoder().canEncode(item.asString())) {
                    throw invalid("每个参数必须是有效文本，不能含空字符");
                }
            }
            arguments = values.toString();
            // 限制进程参数总量，避免操作系统在启动时拒绝过长的命令行。
            if (arguments.getBytes(StandardCharsets.UTF_8).length > 65536) throw invalid("程序参数超过 64 KiB");
        }
        return new RunSettings(id, arguments,
                positive(request, "timeoutSeconds", previous.timeoutSeconds == null ? 300 : previous.timeoutSeconds, Integer.MAX_VALUE),
                positive(request, "maxAttempts", previous.resourceId == null ? 1 : previous.maxAttempts, 3));
    }

    private static int positive(JsonNode request, String name, int fallback, int max) {
        if (!request.has(name)) return fallback;
        JsonNode value = request.get(name);
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1 || value.intValue() > max) {
            throw invalid(name + " 必须为 1 到 " + max + " 的整数");
        }
        return value.intValue();
    }

    private static ResponseStatusException invalid(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }
}
