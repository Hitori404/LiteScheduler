package com.xq.litescheduler.common.exception;

import lombok.Getter;

/** 表示可预期的业务失败，只有经过校验的提示允许展示给客户端。 */
@Getter
public class BusinessException extends RuntimeException {
    private final ErrorCode errorCode;

    /** 使用错误码的默认提示。 */
    public BusinessException(ErrorCode errorCode) {
        this(errorCode, errorCode.getMessage());
    }

    /** 为已知的业务失败附加不含敏感信息的说明。 */
    public BusinessException(ErrorCode errorCode, String message) {
        this(errorCode, message, null);
    }

    /** 保留底层异常，客户端仍只接收默认提示。 */
    public BusinessException(ErrorCode errorCode, Throwable cause) {
        this(errorCode, errorCode.getMessage(), cause);
    }

    /** 保存业务错误码、对外提示和仅供内部诊断的原因。 */
    public BusinessException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }
}
