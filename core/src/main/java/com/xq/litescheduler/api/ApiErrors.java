package com.xq.litescheduler.api;

import com.xq.litescheduler.common.exception.BusinessException;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/** 保留管理接口约定的 ProblemDetail 错误体和 HTTP 状态。 */
@RestControllerAdvice
public class ApiErrors {
    /** 返回请求校验或访问控制拒绝的具体原因。 */
    @ExceptionHandler(ResponseStatusException.class)
    public ProblemDetail describe(ResponseStatusException exception) {
        return exception.getBody();
    }

    /** 仅公开业务错误码对应的状态和对外说明。 */
    @ExceptionHandler(BusinessException.class)
    public ProblemDetail describe(BusinessException exception) {
        return ProblemDetail.forStatusAndDetail(exception.getErrorCode().getHttpStatus(), exception.getMessage());
    }
}
