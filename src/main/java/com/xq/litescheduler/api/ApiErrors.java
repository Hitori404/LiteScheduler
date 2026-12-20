package com.xq.litescheduler.api;

import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

/** 让 API 调用方收到参数、资源或冲突错误的具体原因。 */
@RestControllerAdvice
public class ApiErrors {

    /** 按业务异常返回对应的 HTTP 状态与说明。 */
    @ExceptionHandler(ResponseStatusException.class)
    public ProblemDetail Describe(ResponseStatusException exception) {
        return exception.getBody();
    }
}
