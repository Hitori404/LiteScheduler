package com.xq.litescheduler.job.enums;

import com.xq.litescheduler.common.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

/** 计划管理及按计划查历史的错误码，消息与现有 HTTP 协议保持一致。 */
@Getter
@RequiredArgsConstructor
public enum JobErrorCode implements ErrorCode {
    /** 计划名称不是合法文本或长度超出限制。 */
    INVALID_NAME(2101, "jobName 必须为 1 到 128 个字符", HttpStatus.BAD_REQUEST),
    /** 触发规则不是合法文本或长度超出限制。 */
    INVALID_CRON_TEXT(2102, "cronExpression 必须为 1 到 128 个字符", HttpStatus.BAD_REQUEST),
    /** 触发规则无法解析或没有未来的有效触发点。 */
    INVALID_CRON(2103, "Cron 格式错误或没有未来触发点", HttpStatus.BAD_REQUEST),
    /** 路径参数不是合法的任务编号。 */
    INVALID_JOB_ID(2104, "任务编号必须为正数", HttpStatus.BAD_REQUEST),
    /** 指定计划不存在。 */
    JOB_NOT_FOUND(2105, "计划不存在", HttpStatus.NOT_FOUND),
    /** 计划及其执行历史共享的分页条件无效。 */
    INVALID_PAGE(2106, "limit 取 1 到 100，游标必须为正数", HttpStatus.BAD_REQUEST),
    /** 写请求未携带有效版本。 */
    INVALID_VERSION(2107, "请提供非负整数 version", HttpStatus.BAD_REQUEST),
    /** 版本已变化，或请求与启停状态不匹配。 */
    VERSION_CONFLICT(2108, "计划版本或状态冲突，请重新查询", HttpStatus.CONFLICT),
    /** 压测批次控制计划的触发及启停。 */
    BATCH_MANAGED(2109, "压测计划仅可改名，启停和触发规则由批次统一管理", HttpStatus.CONFLICT),
    /** 程序配置格式、参数内容或数值范围无效。 */
    INVALID_PROGRAM(2110, "程序配置无效", HttpStatus.BAD_REQUEST),
    /** 选择的脚本资源尚未核验或当前实例不支持程序。 */
    RESOURCE_UNAVAILABLE(2111, "请选择已核验的可用脚本", HttpStatus.BAD_REQUEST),
    /** 手动执行的请求编号无效。 */
    INVALID_REQUEST_ID(2112, "请提供 UUID 格式的 requestId", HttpStatus.BAD_REQUEST);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
}
