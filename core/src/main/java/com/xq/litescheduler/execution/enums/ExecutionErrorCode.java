package com.xq.litescheduler.execution.enums;

import com.xq.litescheduler.common.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

/** 执行查询、取消和立即重试的业务错误，保留现有错误说明。 */
@Getter
@RequiredArgsConstructor
public enum ExecutionErrorCode implements ErrorCode {
    /** 路径参数中的执行编号无效。 */
    INVALID_ID(2201, "执行编号必须为正数", HttpStatus.BAD_REQUEST),
    /** 指定的执行记录不存在。 */
    EXECUTION_NOT_FOUND(2202, "执行不存在", HttpStatus.NOT_FOUND),
    /** 立即重试时未提供有效的预期尝试编号。 */
    INVALID_ATTEMPT(2203, "请提供正整数 expectedAttempt", HttpStatus.BAD_REQUEST),
    /** 当前执行与用户查看时的尝试或状态不符。 */
    RETRY_CONFLICT(2204, "执行状态或尝试编号已变化，请重新查询", HttpStatus.CONFLICT),
    /** 仅排队或正在等待重试的执行可被取消。 */
    CANCEL_CONFLICT(2205, "当前执行状态不允许取消，请重新查询", HttpStatus.CONFLICT);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
}
