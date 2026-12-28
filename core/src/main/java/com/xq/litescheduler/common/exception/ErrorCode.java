package com.xq.litescheduler.common.exception;

import org.springframework.http.HttpStatus;

/** 内部业务错误的唯一编号与可公开的响应信息。 */
public interface ErrorCode {
    /** 返回模块内已分配的全局唯一编号。 */
    int getCode();

    /** 返回可直接提供给调用方的中文提示。 */
    String getMessage();

    /** 返回原接口约定的 HTTP 状态。 */
    HttpStatus getHttpStatus();
}
