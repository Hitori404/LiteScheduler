package com.xq.admin.common.exception;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

/** 管理端各功能共用的基础设施错误。 */
@Getter
@RequiredArgsConstructor
public enum CommonErrorCode implements ErrorCode {
    /** 数据源离线，或建立只读事务失败。 */
    DATABASE_UNAVAILABLE(1001, "数据库暂不可用，请检查连接和初始化状态", HttpStatus.SERVICE_UNAVAILABLE),
    /** 未预期的服务端错误，隐藏实现细节。 */
    INTERNAL_ERROR(1002, "服务内部错误", HttpStatus.INTERNAL_SERVER_ERROR);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
}
