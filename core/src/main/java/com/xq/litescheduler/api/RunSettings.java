package com.xq.litescheduler.api;

import com.xq.litescheduler.common.exception.BusinessException;
import com.xq.litescheduler.job.dto.JobProgramDTO;
import com.xq.litescheduler.job.enums.JobErrorCode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 合并旧配置与本次明确提供的字段。旧客户端省略程序设置时保留绑定，只有显式选择模拟执行才能解绑。
 *
 * @param resourceId 已校验格式的脚本编号，模拟执行为空
 * @param programArguments 序列化后的字符串数组，模拟执行为空
 * @param timeoutSeconds 程序超时时间，单位秒，模拟执行为空
 * @param maxAttempts 尝试次数上限，含首次执行
 */
public record RunSettings(Long resourceId, String programArguments, Integer timeoutSeconds, int maxAttempts) {
    /** 模拟执行不绑定脚本，保留三次尝试的原有策略。 */
    public static final RunSettings SIMULATED = new RunSettings(null, null, null, 3);
    private static final int DEFAULT_TIMEOUT_SECONDS = 300;
    private static final int MAX_ARGUMENT_BYTES = 64 * 1024;

    /** 应用本次设置并校验类型、取值范围和参数编码。无效配置抛出业务异常，不读取脚本内容。 */
    public RunSettings apply(JobProgramDTO request, ObjectMapper json) {
        String mode = resourceId == null ? "SIMULATED" : "PYTHON";
        if (request.executionMode() != null) {
            mode = request.executionMode().value();
            if (mode == null) {
                throw invalid("执行方式必须为 SIMULATED 或 PYTHON");
            }
        }
        if ("SIMULATED".equals(mode)) {
            if (request.arguments() != null || request.resourceId() != null
                    || request.timeoutSeconds() != null || request.maxAttempts() != null) {
                throw invalid("请先选择程序执行");
            }
            return SIMULATED;
        }
        if (!"PYTHON".equals(mode)) {
            throw invalid("未知执行方式");
        }
        long script = resolveResource(request.resourceId());
        String arguments = resolveArguments(request.arguments(), json);
        int timeout = timeoutSeconds == null ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
        return new RunSettings(script, arguments,
                positive(request.timeoutSeconds(), "timeoutSeconds", timeout, Integer.MAX_VALUE),
                positive(request.maxAttempts(), "maxAttempts", resourceId == null ? 1 : maxAttempts, 3));
    }

    private long resolveResource(JobProgramDTO.Field<String> field) {
        if (field != null && field.value() == null) {
            throw invalid("资源编号无效");
        }
        String id = field == null ? null : field.value();
        if (field == null && resourceId != null) {
            return resourceId;
        }
        if (id == null || !id.matches("[1-9][0-9]{0,18}")) {
            throw invalid("请选择可用脚本");
        }
        try {
            return Long.parseLong(id);
        } catch (NumberFormatException exception) {
            throw new BusinessException(JobErrorCode.INVALID_PROGRAM, "资源编号超出范围", exception);
        }
    }

    /** 按最终 JSON 的 UTF-8 字节数限制参数总量，空字符串和含空格的参数仍是独立项。 */
    private String resolveArguments(JobProgramDTO.Field<List<String>> field, ObjectMapper json) {
        if (field == null) {
            return programArguments == null ? "[]" : programArguments;
        }
        List<String> values = field.value();
        if (values == null) {
            throw invalid("程序参数必须是字符串数组");
        }
        for (String value : values) {
            if (value == null || value.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
                throw invalid("每个参数必须是有效文本，不能含空字符");
            }
        }
        String arguments = json.writeValueAsString(values);
        if (arguments.getBytes(StandardCharsets.UTF_8).length > MAX_ARGUMENT_BYTES) {
            throw invalid("程序参数超过 64 KiB");
        }
        return arguments;
    }

    private int positive(JobProgramDTO.Field<Integer> field, String name, int fallback, int max) {
        if (field == null) {
            return fallback;
        }
        Integer value = field.value();
        if (value == null || value < 1 || value > max) {
            throw invalid(name + " 必须为 1 到 " + max + " 的整数");
        }
        return value;
    }

    private BusinessException invalid(String reason) {
        return new BusinessException(JobErrorCode.INVALID_PROGRAM, reason);
    }
}
