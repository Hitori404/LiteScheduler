package com.xq.litescheduler.api;

import com.xq.litescheduler.program.service.ProgramService;
import com.xq.litescheduler.program.vo.ProgramResourceVO;
import com.xq.litescheduler.program.ScriptUpload;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;

import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

/** 管理端二进制脚本上传入口，保持资源登记响应与原 HTTP 状态约定。 */
@RestController
@ConditionalOnProperty(name = "litescheduler.console.enabled", havingValue = "true")
@ConditionalOnProperty(name = "litescheduler.programs.endpoint")
public class ProgramResourceApi {
    private final ProgramService programs;
    private final String token;
    private final long maxBytes;

    /** 使用内部管理凭据和单个脚本的字节上限。 */
    public ProgramResourceApi(ProgramService programs, @Value("${console.token:}") String token,
                              @Value("${litescheduler.programs.max-bytes:104857600}") long maxBytes) {
        this.programs = programs;
        this.token = token;
        this.maxBytes = maxBytes;
    }

    /** 先校验凭据，再接收文件。失败重发时必须复用首次请求编号。 */
    @PostMapping(value = "/resources", consumes = "application/octet-stream")
    public ProgramResourceVO upload(@RequestHeader(value = "X-Admin-Token", required = false) String provided,
                                            @RequestParam(required = false) String requestId,
                                            @RequestParam(required = false) String fileName, InputStream body) {
        AdminAccess.require(token, provided);
        try (ScriptUpload script = ScriptUpload.receive(requestId, fileName, body, maxBytes)) {
            return programs.register(script);
        } catch (IOException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "接收脚本失败，请用原请求编号重发", e);
        }
    }
}
