package com.xq.litescheduler.program;

import com.xq.litescheduler.api.AdminAccess;
import com.xq.litescheduler.program.service.DownloadService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ContentDisposition;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

/** 仅在内部凭据校验通过后提供日志和产物的二进制下载。 */
@RestController
@ConditionalOnProperty(name = "litescheduler.programs.endpoint")
class AttemptDownload {
    private final DownloadService downloads;
    private final String token;

    AttemptDownload(DownloadService downloads, @Value("${console.token:}") String token) {
        this.downloads = downloads;
        this.token = token;
    }

    /** 不接受额外查询参数，下载名称只取原始文件名，响应结束后清理临时副本。 */
    @GetMapping("/executions/{execution}/attempts/{attempt}/files/{file}")
    void download(@PathVariable long execution, @PathVariable int attempt, @PathVariable UUID file,
                  HttpServletRequest request, HttpServletResponse response) throws IOException {
        AdminAccess.require(token, request.getHeader("X-Admin-Token"));
        if (request.getQueryString() != null || execution < 1 || attempt < 1) {
            throw new ResponseStatusException(BAD_REQUEST, "下载参数无效");
        }
        try (ScriptUpload copy = downloads.download(execution, attempt, file)) {
            String name = copy.fileName().substring(copy.fileName().lastIndexOf('/') + 1);
            response.setHeader("Content-Disposition", ContentDisposition.attachment()
                    .filename(name, StandardCharsets.UTF_8).build().toString());
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Cache-Control", "no-store");
            response.setContentType("application/octet-stream");
            response.setContentLengthLong(copy.sizeBytes());
            Files.copy(copy.path(), response.getOutputStream());
        }
    }
}
