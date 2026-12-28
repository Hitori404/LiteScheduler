package com.xq.litescheduler.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 调度实例内部管理入口的凭据校验，缺少服务端配置时一律拒绝。 */
public final class AdminAccess {
    private AdminAccess() {}

    /** 校验配置与请求提供的管理凭据，不在错误详情或日志中披露凭据。 */
    public static void require(String expected, String provided) {
        if (expected == null || expected.isBlank() || provided == null
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                                          provided.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "管理服务凭据无效");
        }
    }
}
