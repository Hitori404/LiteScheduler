package com.xq.admin.common.exception;

import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/** 保持控制台原有的 HTTP 状态和 ProblemDetail 协议，绑定错误交给 MVC。 */
@RestControllerAdvice
@Order(0)
public class GlobalExceptionHandler {
    /** 调度实例返回的状态及经过网关过滤的错误信息需要原样转发。 */
    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail describe(ResponseStatusException error) {
        return error.getBody();
    }

    /** 业务异常只公开中文提示，保留原有 detail 字段。 */
    @ExceptionHandler(BusinessException.class)
    ProblemDetail describe(BusinessException error) {
        return ProblemDetail.forStatusAndDetail(error.getErrorCode().getHttpStatus(), error.getMessage());
    }

    /** 数据库断连时不能把 SQL 和连接参数带入响应。 */
    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail unavailable() {
        ErrorCode code = CommonErrorCode.DATABASE_UNAVAILABLE;
        return ProblemDetail.forStatusAndDetail(code.getHttpStatus(), code.getMessage());
    }
}
