package com.xq.litescheduler.program;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static com.xq.litescheduler.program.ProgramStorage.Verification.*;

@Service
@ConditionalOnProperty(name = "litescheduler.programs.endpoint")
public class ProgramRegistry {
    private final JdbcClient jdbc;
    private final ProgramStorage storage;
    private final String bucket;

    ProgramRegistry(JdbcClient jdbc, ProgramStorage storage, @Value("${litescheduler.programs.bucket}") String bucket) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.bucket = bucket;
    }

    public record Resource(String resourceId, String fileName, String entryPoint, long sizeBytes,
                           String status, String failureReason) {}

    private record Registration(String fileName, long sizeBytes, String sha256, String bucket, String objectKey,
                                long verificationVersion) {}

    private record Source(String requestId, String fileName, String entryPoint, long sizeBytes, String sha256,
                          String bucket, String objectKey) {}

    public ScriptUpload fetch(long resourceId) throws IOException {
        var source = jdbc.sql("""
                SELECT request_id, file_name, entry_point, size_bytes, sha256, bucket, object_key
                FROM program_resource WHERE resource_id = ? AND status = 'READY'
                """).param(resourceId).query(Source.class).optional()
                .orElseThrow(() -> new IllegalArgumentException("程序资源不存在或不可用"));
        String name = source.entryPoint();
        if (!bucket.equals(source.bucket()) || !source.fileName().equals(name)
                || !ScriptUpload.validName(name) || source.sizeBytes() < 1) {
            throw new IllegalArgumentException("程序入口或登记信息无效");
        }
        var script = new ScriptUpload(source.requestId(), name, Files.createTempFile("lite-run-", ".py"),
                source.sizeBytes(), source.sha256());
        try {
            storage.download(bucket, source.objectKey(), script);
            return script;
        } catch (IOException | RuntimeException e) {
            script.close();
            throw e;
        }
    }

    public Resource register(ScriptUpload script) {
        var registration = find(script.requestId()).orElseGet(() -> reserve(script));
        if (!registration.fileName().equals(script.fileName()) || registration.sizeBytes() != script.sizeBytes()
                || !registration.sha256().equals(script.sha256())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该请求编号已用于其他文件，请核对原提交");
        }
        var check = storage.save(registration.bucket(), registration.objectKey(), script);
        if (check == MATCH) {
            jdbc.sql("""
                    UPDATE program_resource
                    SET status = 'READY', failure_reason = NULL, verification_version = verification_version + 1
                    WHERE request_id = ?
                    """).param(script.requestId()).update();
        } else {
            // 迟到的失败不能覆盖其他节点刚完成的校验。仅暂时不可达时也保留已核验的成功。
            jdbc.sql("""
                    UPDATE program_resource SET status = 'FAILED', failure_reason = ?
                    WHERE request_id = ? AND verification_version = ? AND (status <> 'READY' OR ?)
                    """).params(check.failureReason, script.requestId(), registration.verificationVersion(),
                    check != UNAVAILABLE).update();
        }
        return jdbc.sql("""
                SELECT resource_id, file_name, entry_point, size_bytes, status, failure_reason
                FROM program_resource WHERE request_id = ?
                """).param(script.requestId()).query(Resource.class).single();
    }

    private Optional<Registration> find(String requestId) {
        return jdbc.sql("""
                SELECT file_name, size_bytes, sha256, bucket, object_key, verification_version
                FROM program_resource WHERE request_id = ?
                """).param(requestId).query(Registration.class).optional();
    }

    // 先提交唯一登记，跨节点重发始终能取得同一个对象位置。存储 I/O 期间不持有数据库锁。
    private Registration reserve(ScriptUpload script) {
        String key = "scripts/" + UUID.randomUUID();
        try {
            jdbc.sql("""
                    INSERT INTO program_resource
                        (request_id, file_name, entry_point, size_bytes, sha256, bucket, object_key, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(script.requestId(), script.fileName(), script.fileName(), script.sizeBytes(),
                    script.sha256(), bucket, key, LocalDateTime.now(ZoneOffset.UTC).withNano(0)).update();
            return new Registration(script.fileName(), script.sizeBytes(), script.sha256(), bucket, key, 0);
        } catch (DuplicateKeyException collision) {
            return find(script.requestId()).orElseThrow(() -> collision);
        }
    }
}
