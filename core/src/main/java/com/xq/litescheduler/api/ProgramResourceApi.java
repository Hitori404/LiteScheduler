package com.xq.litescheduler.api;

import com.xq.litescheduler.program.ProgramRegistry;
import com.xq.litescheduler.program.ScriptUpload;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;

import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@RestController
@ConditionalOnProperty(name = "litescheduler.console.enabled", havingValue = "true")
@ConditionalOnProperty(name = "litescheduler.programs.endpoint")
public class ProgramResourceApi {
    private final ProgramRegistry programs;
    private final String token;
    private final long maxBytes;

    public ProgramResourceApi(ProgramRegistry programs, @Value("${console.token:}") String token,
                              @Value("${litescheduler.programs.max-bytes:104857600}") long maxBytes) {
        this.programs = programs;
        this.token = token;
        this.maxBytes = maxBytes;
    }

    @PostMapping(value = "/resources", consumes = "application/octet-stream")
    public ProgramRegistry.Resource upload(@RequestHeader(value = "X-Admin-Token", required = false) String provided,
                                            @RequestParam(required = false) String requestId,
                                            @RequestParam(required = false) String fileName, InputStream body) {
        AdminAccess.require(token, provided);
        try (var script = ScriptUpload.receive(requestId, fileName, body, maxBytes)) {
            return programs.register(script);
        } catch (IOException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "接收脚本失败，请用原请求编号重发");
        }
    }
}
