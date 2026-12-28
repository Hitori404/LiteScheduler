package com.xq.litescheduler.program;

import com.xq.litescheduler.common.TraceContext;
import com.xq.litescheduler.program.mapper.DeliveryMapper;
import com.xq.litescheduler.program.mapper.DeliveryMapper.FileEntry;
import com.xq.litescheduler.program.mapper.DeliveryMapper.Pending;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** 领取时绑定原卷。监督进程关闭工作目录前发布清单，登记事务与程序结果事务互相独立。 */
@Slf4j
@Component
@ConditionalOnProperty(name = "litescheduler.files.stage")
public class AttemptFiles {
    private static final int FILE_BATCH_SIZE = 100;

    private final DeliveryMapper mapper;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Path root;
    private final int logDays;
    private final int artifactDays;

    /** 设置暂存卷和保留策略。日志和产物的保留天数均须为正整数。 */
    public AttemptFiles(DeliveryMapper mapper, TransactionTemplate transactions, ObjectMapper json,
                        @Value("${litescheduler.files.stage}") Path root,
                        @Value("${litescheduler.files.log-days:7}") int logDays,
                        @Value("${litescheduler.files.artifact-days:30}") int artifactDays) {
        if (logDays < 1 || artifactDays < 1) {
            throw new IllegalArgumentException("保留天数必须为正数");
        }
        this.mapper = mapper;
        this.transactions = transactions;
        this.json = json;
        this.root = root;
        this.logDays = logDays;
        this.artifactDays = artifactDays;
    }

    /** 按输出类型限定允许访问的存储桶，未知类型抛出参数异常，禁止指向程序源码桶。 */
    public static String bucket(String kind) {
        return switch (kind) {
            case "ARTIFACT" -> "lite-artifacts";
            case "STDOUT", "STDERR" -> "lite-logs";
            default -> throw new IllegalArgumentException("无效的文件类型");
        };
    }

    /** 由文件 UUID 生成唯一的输出对象键，上传、下载和删除都使用同一规则。 */
    public static String key(UUID id) {
        return "attempts/" + id;
    }

    String volume() throws IOException {
        return UUID.fromString(Files.readString(root.resolve("volume"))).toString();
    }

    /** 在执行领取事务内绑定执行编号、尝试号与当前卷。暂存卷不可读时抛错回滚本次领取。 */
    public void reserve(long executionId, int attemptNo) {
        try {
            mapper.reserve(executionId, attemptNo, volume());
        } catch (IOException e) {
            throw new IllegalStateException("暂存卷未就绪", e);
        }
    }

    Path directory(String token) {
        return root.resolve(UUID.fromString(token).toString());
    }

    /** 监督进程登记的单份输出，预览及截断标记仅在提供日志预览时有效。 */
    private record Entry(UUID fileId, String kind, String fileName, long sizeBytes, String sha256,
                         String preview, Boolean truncated) {
    }

    /** 已结束尝试的输出清单。无法登记时原因可非空，文件列表允许为空。 */
    private record Manifest(List<Entry> files, String reason) {
    }

    void collect(String volume) {
        for (Pending attempt : mapper.listCollectable(volume)) {
            try (TraceContext scope = TraceContext.open()) {
                MDC.put("executionId", Long.toString(attempt.executionId()));
                Path dir = directory(attempt.deliveryToken());
                Manifest manifest = readManifest(volume, attempt, dir);
                if (manifest == null) {
                    continue;
                }
                register(attempt, manifest);
                if (!attempt.volumeLost()) {
                    removeUnregistered(dir, manifest);
                }
            } catch (IOException | JacksonException e) {
                // 临时读失败不证明原件丢失，下一轮仍按原卷核对。
                log.warn("清单暂不可读，执行={} 尝试={} 原因={}",
                        attempt.executionId(), attempt.attemptNo(), e.getClass().getSimpleName());
            }
        }
    }

    /** 写入标记未消失或当前挂载状态不确定时返回空值，留到下一轮核实。 */
    private Manifest readManifest(String volume, Pending attempt, Path dir) throws IOException {
        if (attempt.volumeLost()) {
            return new Manifest(List.of(), "原卷丢失，未能登记文件");
        }
        if (!Files.notExists(dir.resolve("writing"), NOFOLLOW_LINKS)) {
            return null;
        }
        Path manifest = dir.resolve("manifest.json");
        if (Files.isRegularFile(manifest, NOFOLLOW_LINKS)) {
            return json.readValue(Files.readAllBytes(manifest), Manifest.class);
        }
        if (Files.notExists(manifest, NOFOLLOW_LINKS) && volume.equals(volume())) {
            String reason = attempt.exitCode() == null ? "未获取程序输出" : "暂存失败，空间不足或暂存卷不可写";
            return new Manifest(List.of(), reason);
        }
        return null;
    }

    /** 清单登记事务成功后只移除临时标记和未登记的残件，保留需要核对的原件。 */
    private void removeUnregistered(Path dir, Manifest manifest) throws IOException {
        if (!Files.isDirectory(dir, NOFOLLOW_LINKS)) {
            return;
        }
        Set<String> ids = manifest.files().stream().map(entry -> entry.fileId().toString()).collect(Collectors.toSet());
        try (Stream<Path> paths = Files.list(dir)) {
            for (Path path : paths.toList()) {
                if (!ids.contains(path.getFileName().toString())) {
                    Files.deleteIfExists(path);
                }
            }
        }
        if (ids.isEmpty()) {
            Files.deleteIfExists(dir);
        }
    }

    /** 取得登记权和写入全部文件同事务提交。过期时间以尝试实际结束时间起算，恢复不会延长。 */
    private void register(Pending attempt, Manifest manifest) {
        transactions.executeWithoutResult(tx -> {
            int changed = mapper.finishCollection(attempt.executionId(), attempt.attemptNo(), manifest.reason());
            if (changed != 1 || manifest.files().isEmpty()) {
                return;
            }
            List<FileEntry> batch = new ArrayList<>(FILE_BATCH_SIZE);
            for (Entry file : manifest.files()) {
                int days = "ARTIFACT".equals(file.kind()) ? artifactDays : logDays;
                batch.add(new FileEntry(file.fileId().toString(), attempt.executionId(), attempt.attemptNo(),
                        file.kind(), file.fileName(), bucket(file.kind()), key(file.fileId()), file.sizeBytes(),
                        file.sha256(), file.preview(), Boolean.TRUE.equals(file.truncated()),
                        attempt.finishedAt().plusDays(days)));
                if (batch.size() == FILE_BATCH_SIZE) {
                    mapper.insertFiles(batch);
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                mapper.insertFiles(batch);
            }
        });
    }
}
