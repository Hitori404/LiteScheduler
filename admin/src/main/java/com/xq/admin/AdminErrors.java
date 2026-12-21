package com.xq.admin;

import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@RestControllerAdvice
@Order(0)
class AdminErrors {
    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail describe(ResponseStatusException error) {
        return error.getBody();
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ProblemDetail unavailable() {
        return ProblemDetail.forStatusAndDetail(SERVICE_UNAVAILABLE, "数据库暂不可用，请检查连接和初始化状态");
    }
}
