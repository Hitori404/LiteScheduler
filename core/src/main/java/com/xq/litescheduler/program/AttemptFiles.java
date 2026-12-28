package com.xq.litescheduler.program;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 领取时绑定原卷。监督进程关闭工作目录前发布清单，登记事务与程序结果事务互相独立。 */
@Component
@ConditionalOnProperty(name = "litescheduler.files.stage")
public class AttemptFiles {
    private static final Logger logger = LoggerFactory.getLogger(AttemptFiles.class);
    private final JdbcClient jdbc;
    private final JdbcTemplate batch;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Path root;
    private final int logDays;
    private final int artifactDays;

    public AttemptFiles(JdbcClient jdbc, JdbcTemplate batch, TransactionTemplate transactions, ObjectMapper json,
                        @Value("${litescheduler.files.stage}") Path root,
                        @Value("${litescheduler.files.log-days:7}") int logDays,
                        @Value("${litescheduler.files.artifact-days:30}") int artifactDays) {
        if (logDays < 1 || artifactDays < 1) throw new IllegalArgumentException("保留天数必须为正数");
        this.jdbc = jdbc;
        this.batch = batch;
        this.transactions = transactions;
        this.json = json;
        this.root = root;
        this.logDays = logDays;
        this.artifactDays = artifactDays;
    }

    static String bucket(String kind) {
        return switch (kind) {
            case "ARTIFACT" -> "lite-artifacts";
            case "STDOUT", "STDERR" -> "lite-logs";
            default -> throw new IllegalArgumentException("无效的文件类型");
        };
    }

    static String key(UUID id) {
        return "attempts/" + id;
    }

    String volume() throws IOException {
        return UUID.fromString(Files.readString(root.resolve("volume"))).toString();
    }

    public void reserve(long executionId, int attemptNo) {
        try {
            jdbc.sql("INSERT INTO attempt_output (execution_id,attempt_no,volume_id) VALUES (?,?,?)")
                    .params(executionId, attemptNo, volume()).update();
        } catch (IOException e) {
            throw new IllegalStateException("暂存卷未就绪", e);
        }
    }

    Path directory(String token) {
        return root.resolve(UUID.fromString(token).toString());
    }

    private record Pending(long executionId, int attemptNo, String deliveryToken, LocalDateTime finishedAt,
                           Integer exitCode, boolean volumeLost) {}
    private record Entry(UUID fileId, String kind, String fileName, long sizeBytes, String sha256,
                         String preview, Boolean truncated) {}
    private record Manifest(List<Entry> files, String reason) {}

    void collect(String volume) {
        var pending = jdbc.sql("""
                SELECT a.execution_id, a.attempt_no, a.delivery_token, a.finished_at, a.exit_code, o.volume_lost
                FROM attempt_output o JOIN job_attempt a USING (execution_id,attempt_no)
                WHERE o.collecting AND (o.volume_id=? OR o.volume_lost) AND a.finished_at IS NOT NULL
                ORDER BY a.finished_at LIMIT 100
                """).param(volume).query(Pending.class).list();
        for (var attempt : pending) {
            try {
                var dir = directory(attempt.deliveryToken);
                if (!attempt.volumeLost && !Files.notExists(dir.resolve("writing"), NOFOLLOW_LINKS)) continue;
                var manifest = dir.resolve("manifest.json");
                Manifest result;
                if (attempt.volumeLost) {
                    result = new Manifest(List.of(), "原卷丢失，未能登记文件");
                } else if (Files.isRegularFile(manifest, NOFOLLOW_LINKS)) {
                    result = json.readValue(Files.readAllBytes(manifest), Manifest.class);
                } else if (Files.notExists(manifest, NOFOLLOW_LINKS) && volume.equals(volume())) {
                    result = new Manifest(List.of(), attempt.exitCode == null ? "未获取程序输出" : "暂存失败，空间不足或暂存卷不可写");
                } else {
                    continue;
                }
                register(attempt, result);
                if (!attempt.volumeLost) {
                    // 清理清单和未登记的半份副本，保留仍需核对的原件。
                    var ids = result.files.stream().map(e -> e.fileId.toString()).collect(Collectors.toSet());
                    if (Files.isDirectory(dir, NOFOLLOW_LINKS)) {
                        try (var paths = Files.list(dir)) {
                            for (var p : paths.toList()) if (!ids.contains(p.getFileName().toString())) Files.deleteIfExists(p);
                        }
                        if (ids.isEmpty()) Files.deleteIfExists(dir);
                    }
                }
            } catch (IOException | JacksonException e) {
                // 临时读失败不证明原件丢失，下一轮仍按原卷核对。
                logger.warn("清单暂不可读，执行={} 尝试={} 原因={}",
                        attempt.executionId, attempt.attemptNo, e.getClass().getSimpleName());
            }
        }
    }

    private void register(Pending attempt, Manifest manifest) {
        transactions.executeWithoutResult(tx -> {
            int changed = jdbc.sql("""
                    UPDATE attempt_output SET collecting=FALSE, reason=?
                    WHERE execution_id=? AND attempt_no=? AND collecting=TRUE
                    """).params(manifest.reason, attempt.executionId, attempt.attemptNo).update();
            if (changed != 1 || manifest.files.isEmpty()) return;
            batch.batchUpdate("""
                    INSERT INTO attempt_file (file_id,execution_id,attempt_no,kind,file_name,bucket,object_key,
                                              size_bytes,sha256,preview,truncated,expires_at)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                    """, manifest.files, 100, (s, file) -> {
                boolean artifact = file.kind.equals("ARTIFACT");
                s.setString(1, file.fileId.toString());
                s.setLong(2, attempt.executionId);
                s.setInt(3, attempt.attemptNo);
                s.setString(4, file.kind);
                s.setString(5, file.fileName);
                s.setString(6, bucket(file.kind));
                s.setString(7, key(file.fileId));
                s.setLong(8, file.sizeBytes);
                s.setString(9, file.sha256);
                s.setString(10, file.preview);
                s.setBoolean(11, Boolean.TRUE.equals(file.truncated));
                s.setObject(12, attempt.finishedAt.plusDays(artifact ? artifactDays : logDays));
            });
        });
    }
}
