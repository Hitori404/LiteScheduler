package com.xq.litescheduler.program;

import com.xq.litescheduler.api.AdminAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ContentDisposition;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

import static org.springframework.http.HttpStatus.*;

@RestController
@ConditionalOnProperty(name = "litescheduler.programs.endpoint")
class AttemptDownload {
    private final JdbcClient jdbc;
    private final ProgramStorage storage;
    private final String token;

    AttemptDownload(JdbcClient jdbc, ProgramStorage storage, @Value("${console.token:}") String token) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.token = token;
    }

    private record Registered(String fileName, String kind, long sizeBytes, String sha256, String bucket,
                              String objectKey, String status, boolean expired) {}

    @GetMapping("/executions/{execution}/attempts/{attempt}/files/{file}")
    void download(@PathVariable long execution, @PathVariable int attempt, @PathVariable UUID file,
                  HttpServletRequest request, HttpServletResponse response) throws IOException {
        AdminAccess.require(token, request.getHeader("X-Admin-Token"));
        if (request.getQueryString() != null || execution < 1 || attempt < 1) {
            throw new ResponseStatusException(BAD_REQUEST, "下载参数无效");
        }
        var item = jdbc.sql("""
                SELECT file_name,kind,size_bytes,sha256,bucket,object_key,status,expires_at<=UTC_TIMESTAMP(6) AS expired
                FROM attempt_file WHERE execution_id=? AND attempt_no=? AND file_id=?
                """).params(execution, attempt, file.toString()).query(Registered.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "文件不存在"));
        if (item.expired || "EXPIRED".equals(item.status)) throw new ResponseStatusException(GONE, "文件已过期");
        if (!"READY".equals(item.status)) throw new ResponseStatusException(CONFLICT, "文件暂不可下载");
        if (!AttemptFiles.bucket(item.kind).equals(item.bucket) || !AttemptFiles.key(file).equals(item.objectKey)) {
            throw new ResponseStatusException(CONFLICT, "文件登记异常");
        }
        // 写响应前按数据库登记大小和摘要校验，避免错误内容或半份文件以 200 返回。
        try (var copy = new ScriptUpload(file.toString(), item.fileName, Files.createTempFile("lite-file-", ".tmp"),
                item.sizeBytes, item.sha256)) {
            try {
                storage.download(item.bucket, item.objectKey, copy);
            } catch (IllegalArgumentException missing) {
                jdbc.sql("UPDATE attempt_file SET status='DAMAGED' WHERE file_id=? AND status='READY'")
                        .param(file.toString()).update();
                throw new ResponseStatusException(CONFLICT, "文件缺失或校验失败");
            } catch (IllegalStateException unavailable) {
                throw new ResponseStatusException(SERVICE_UNAVAILABLE, "存储暂不可用");
            }
            if (!jdbc.sql("SELECT expires_at>UTC_TIMESTAMP(6) AND status='READY' FROM attempt_file WHERE file_id=?")
                    .param(file.toString()).query(Boolean.class).single()) {
                throw new ResponseStatusException(GONE, "文件已过期");
            }
            String name = item.fileName.substring(item.fileName.lastIndexOf('/') + 1);
            response.setHeader("Content-Disposition", ContentDisposition.attachment()
                    .filename(name, StandardCharsets.UTF_8).build().toString());
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Cache-Control", "no-store");
            response.setContentType("application/octet-stream");
            response.setContentLengthLong(item.sizeBytes);
            Files.copy(copy.path(), response.getOutputStream());
        }
    }
}
