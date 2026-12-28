package com.xq.litescheduler.api;

import com.fasterxml.jackson.annotation.JsonFormat;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** 详情只返回可展示的字段。即使清理任务停机，达到保留期也不能显示为可下载。 */
public record AttemptOutput(int attemptNo, boolean collecting, String reason, List<FileView> files) {
    public record FileView(String fileId, String kind, String fileName, long sizeBytes, String preview,
                           boolean truncated, boolean incomplete, String status,
                           @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime expiresAt) {}

    public static List<AttemptOutput> read(JdbcClient jdbc, long id) {
        var now = LocalDateTime.now(ZoneOffset.UTC);
        return jdbc.sql("""
                SELECT attempt_no, collecting, reason FROM attempt_output
                WHERE execution_id=? ORDER BY attempt_no
                """).param(id).query((rs, row) -> {
            int attempt = rs.getInt("attempt_no");
            var files = jdbc.sql("""
                    SELECT f.file_id, f.kind, f.file_name, f.size_bytes, f.preview, f.truncated,
                           (f.kind='ARTIFACT' AND a.result='FAILED') AS incomplete,
                           CASE WHEN f.expires_at<=? THEN 'EXPIRED' ELSE f.status END AS status, f.expires_at
                    FROM attempt_file f JOIN job_attempt a
                      ON a.execution_id=f.execution_id AND a.attempt_no=f.attempt_no
                    WHERE f.execution_id=? AND f.attempt_no=? ORDER BY f.kind DESC, f.file_name, f.file_id
                    """).params(now, id, attempt).query(FileView.class).list();
            return new AttemptOutput(attempt, rs.getBoolean("collecting"), rs.getString("reason"), files);
        }).list();
    }
}
