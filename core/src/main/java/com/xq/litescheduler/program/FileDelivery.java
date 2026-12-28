package com.xq.litescheduler.program;

import com.xq.litescheduler.common.TraceContext;
import com.xq.litescheduler.program.mapper.DeliveryMapper;
import com.xq.litescheduler.program.mapper.DeliveryMapper.Delivery;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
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

/** 只处理已结束的尝试。对象存储访问期间不持有数据库锁，也不占用调度或续租线程。 */
@Component
@Slf4j
@RequiredArgsConstructor
@ConditionalOnProperty(name = "litescheduler.files.stage")
public class FileDelivery {
    private final DeliveryMapper mapper;
    private final AttemptFiles files;
    private final ProgramStorage storage;

    /** 为收集、投递、过期清理分别预留一个线程，单项耗时不会阻塞其他工作。 */
    @Bean
    static ThreadPoolTaskScheduler fileScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("file-");
        scheduler.setPoolSize(3);
        return scheduler;
    }

    /** 在当前卷登记已结束尝试的文件清单，卷不可读时抛出 IOException。 */
    @Scheduled(scheduler = "fileScheduler", fixedDelay = 1000)
    public void collect() throws IOException {
        try (TraceContext scope = TraceContext.open()) {
            files.collect(files.volume());
        }
    }

    /** 根据文件类型和 UUID 复核登记的位置，禁止命中不属于本次尝试输出的对象。 */
    private boolean validLocation(Delivery file) {
        return AttemptFiles.bucket(file.kind()).equals(file.bucket())
                && AttemptFiles.key(UUID.fromString(file.fileId())).equals(file.objectKey());
    }

    /** 按到期顺序上传或核对输出。卷不可读时抛出 IOException，单文件故障留待下轮处理。 */
    @Scheduled(scheduler = "fileScheduler", fixedDelay = 2000)
    public void deliver() throws IOException {
        try (TraceContext scope = TraceContext.open()) {
            String volume = files.volume();
            for (Delivery file : mapper.listPending(volume)) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                try {
                    deliver(volume, file);
                } catch (SdkException | IOException e) {
                    log.warn("暂存或存储暂不可用，等待核对文件 {}", file.fileId());
                }
            }
            clearLocal(volume);
        }
    }

    private void deliver(String volume, Delivery file) throws IOException {
        if (!validLocation(file)) {
            mapper.markDamaged(file.fileId());
            return;
        }
        Path path = files.directory(file.deliveryToken()).resolve(UUID.fromString(file.fileId()).toString());
        // 此处只借用原件进行上传和校验。关闭 ScriptUpload 会删除文件，必须交给 clearLocal 统一清理。
        ScriptUpload source = new ScriptUpload(file.fileId(), file.fileName(), path, file.sizeBytes(), file.sha256());
        if (!file.expiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            return;
        }
        // 只在原卷明确缺件或维护者确认整卷丢失时查证唯一副本。网络异常仍是待传。
        boolean absent = file.volumeLost() || Files.notExists(path, NOFOLLOW_LINKS) && volume.equals(files.volume());
        ProgramStorage.Verification check;
        if (absent) {
            check = storage.verify(file.bucket(), file.objectKey(), source);
        } else {
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                return;
            }
            check = storage.save(file.bucket(), file.objectKey(), source);
        }
        String state = switch (check) {
            case MATCH -> "READY";
            case MISMATCH -> "DAMAGED";
            case MISSING -> absent ? "LOST" : null;
            case UNAVAILABLE -> null;
        };
        int updated = state == null ? 0 : mapper.updateStatus(file.fileId(), state);
        if (updated == 0 && !file.expiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            // 上传期间刚好过期，再清理一次可能迟到的对象，不恢复下载。
            mapper.retryObjectCleanup(file.fileId());
        }
    }

    private void clearLocal(String volume) {
        for (Delivery file : mapper.listLocalCleanup(volume)) {
            try {
                if (!file.volumeLost()) {
                    Path dir = files.directory(file.deliveryToken());
                    Files.deleteIfExists(dir.resolve(UUID.fromString(file.fileId()).toString()));
                    Files.deleteIfExists(dir.resolve("manifest.json"));
                    try {
                        Files.deleteIfExists(dir);
                    } catch (DirectoryNotEmptyException otherFiles) {
                        // 同一尝试还有其他原件。
                    }
                }
                mapper.markLocalClean(file.fileId());
            } catch (IOException unavailable) {
                log.warn("稍后清理暂存文件 {}", file.fileId());
            }
        }
    }

    /** 先使到期记录禁止访问，再分别清理原卷和对象存储；任何一方不可用时保留待清理状态。 */
    @Scheduled(scheduler = "fileScheduler", fixedDelay = 10000)
    public void expire() {
        try (TraceContext scope = TraceContext.open()) {
            mapper.expireFiles();
            try {
                clearLocal(files.volume());
            } catch (IOException offline) {
                log.warn("暂存卷不可用，等待原卷重新挂载");
            }
            for (Delivery file : mapper.listObjectCleanup()) {
                try {
                    if (!validLocation(file)) {
                        log.warn("跳过登记位置异常的过期文件 {}", file.fileId());
                        continue;
                    }
                    storage.delete(file.bucket(), file.objectKey());
                    mapper.markObjectClean(file.fileId());
                } catch (SdkException unavailable) {
                    log.warn("稍后清理过期对象 {}", file.fileId());
                    return;
                }
            }
        }
    }
}
