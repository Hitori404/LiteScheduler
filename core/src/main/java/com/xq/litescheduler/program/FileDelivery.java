package com.xq.litescheduler.program;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkException;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 只处理已结束的尝试。OSS 网络调用期间不持有数据库锁，也不占用调度、续租线程。 */
@Component
@ConditionalOnProperty(name = "litescheduler.files.stage")
public class FileDelivery {
    private static final Logger logger = LoggerFactory.getLogger(FileDelivery.class);
    private final JdbcClient jdbc;
    private final AttemptFiles files;
    private final ProgramStorage storage;

    public FileDelivery(JdbcClient jdbc, AttemptFiles files, ProgramStorage storage) {
        this.jdbc = jdbc;
        this.files = files;
        this.storage = storage;
    }

    @Bean
    static ThreadPoolTaskScheduler fileScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("file-");
        scheduler.setPoolSize(3);
        return scheduler;
    }

    @Scheduled(scheduler = "fileScheduler", fixedDelay = 1000)
    public void collect() throws IOException {
        files.collect(files.volume());
    }

    private record Delivery(String fileId, String kind, String bucket, String objectKey, String fileName, long sizeBytes,
                            String sha256, String deliveryToken, boolean volumeLost, LocalDateTime expiresAt) {
        boolean validLocation() {
            return AttemptFiles.bucket(kind).equals(bucket) && AttemptFiles.key(UUID.fromString(fileId)).equals(objectKey);
        }
    }

    private static final String SELECT = """
            SELECT f.file_id,f.kind,f.bucket,f.object_key,f.file_name,f.size_bytes,f.sha256,a.delivery_token,
                   o.volume_lost,f.expires_at FROM attempt_file f
            JOIN attempt_output o USING (execution_id,attempt_no) JOIN job_attempt a USING (execution_id,attempt_no)
            """;

    @Scheduled(scheduler = "fileScheduler", fixedDelay = 2000)
    public void deliver() throws IOException {
        String volume = files.volume();
        var pending = jdbc.sql(SELECT + """
                WHERE f.status='PENDING' AND f.expires_at>UTC_TIMESTAMP(6) AND (o.volume_id=? OR o.volume_lost)
                ORDER BY f.expires_at,f.file_id LIMIT 128
                """).param(volume).query(Delivery.class).list();
        for (var file : pending) {
            if (Thread.currentThread().isInterrupted()) return;
            try {
                deliver(volume, file);
            } catch (SdkException | IOException e) {
                logger.warn("暂存或存储暂不可用，等待核对文件 {}", file.fileId);
            }
        }
        clearLocal(volume);
    }

    private void deliver(String volume, Delivery file) throws IOException {
        if (!file.validLocation()) {
            jdbc.sql("UPDATE attempt_file SET status='DAMAGED' WHERE file_id=? AND status='PENDING'")
                    .param(file.fileId).update();
            return;
        }
        var path = files.directory(file.deliveryToken).resolve(UUID.fromString(file.fileId).toString());
        var source = new ScriptUpload(file.fileId, file.fileName, path, file.sizeBytes, file.sha256);
        if (!file.expiresAt.isAfter(LocalDateTime.now(ZoneOffset.UTC))) return;
        // 只在原卷明确缺件或维护者确认整卷丢失时查证唯一副本。网络异常仍是待传。
        boolean absent = file.volumeLost || Files.notExists(path, NOFOLLOW_LINKS) && volume.equals(files.volume());
        ProgramStorage.Verification check;
        if (absent) {
            check = storage.verify(file.bucket, file.objectKey, source);
        } else {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return;
            check = storage.save(file.bucket, file.objectKey, source);
        }
        String state = switch (check) {
            case MATCH -> "READY";
            case MISMATCH -> "DAMAGED";
            case MISSING -> absent ? "LOST" : null;
            case UNAVAILABLE -> null;
        };
        int updated = state == null ? 0 : jdbc.sql("""
                UPDATE attempt_file SET status=? WHERE file_id=? AND status='PENDING' AND expires_at>UTC_TIMESTAMP(6)
                """).params(state, file.fileId).update();
        if (updated == 0 && !file.expiresAt.isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            // 上传期间刚好过期，再清理一次可能迟到的对象，不恢复下载。
            jdbc.sql("UPDATE attempt_file SET object_clean=FALSE WHERE file_id=? AND expires_at<=UTC_TIMESTAMP(6)")
                    .param(file.fileId).update();
        }
    }

    private void clearLocal(String volume) {
        var completed = jdbc.sql(SELECT + """
                WHERE (o.volume_id=? OR o.volume_lost) AND NOT f.local_clean
                  AND (f.status IN ('READY','LOST','EXPIRED') OR f.expires_at<=UTC_TIMESTAMP(6)) LIMIT 256
                """).param(volume).query(Delivery.class).list();
        for (var file : completed) {
            try {
                if (!file.volumeLost) {
                    Path dir = files.directory(file.deliveryToken);
                    Files.deleteIfExists(dir.resolve(UUID.fromString(file.fileId).toString()));
                    Files.deleteIfExists(dir.resolve("manifest.json"));
                    try {
                        Files.deleteIfExists(dir);
                    } catch (DirectoryNotEmptyException otherFiles) {
                        // 同一尝试还有其他原件。
                    }
                }
                jdbc.sql("UPDATE attempt_file SET local_clean=TRUE WHERE file_id=?").param(file.fileId).update();
            } catch (IOException unavailable) {
                logger.warn("稍后清理暂存文件 {}", file.fileId);
            }
        }
    }

    @Scheduled(scheduler = "fileScheduler", fixedDelay = 10000)
    public void expire() {
        jdbc.sql("""
                UPDATE attempt_file SET status='EXPIRED' WHERE status<>'EXPIRED' AND expires_at<=UTC_TIMESTAMP(6)
                """).update();
        try {
            clearLocal(files.volume());
        } catch (IOException offline) {
            logger.warn("暂存卷不可用，等待原卷重新挂载");
        }
        var expired = jdbc.sql(SELECT + " WHERE f.status='EXPIRED' AND NOT f.object_clean LIMIT 128")
                .query(Delivery.class).list();
        for (var file : expired) {
            try {
                if (!file.validLocation()) {
                    logger.warn("跳过登记位置异常的过期文件 {}", file.fileId);
                    continue;
                }
                storage.delete(file.bucket, file.objectKey);
                jdbc.sql("UPDATE attempt_file SET object_clean=TRUE WHERE file_id=?").param(file.fileId).update();
            } catch (SdkException unavailable) {
                logger.warn("稍后清理过期对象 {}", file.fileId);
                return;
            }
        }
    }
}
