package com.xq.admin.benchmark;

import com.xq.admin.batch.ReportEvidence;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

@Component
public class ReportStore implements ReportEvidence {
    private final ObjectMapper json;
    final Path home;
    final String project;

    ReportStore(ObjectMapper json, @Value("${console.state:.litescheduler}") String root,
                @Value("${console.project:litescheduler-console}") String project) {
        this.json = json;
        this.project = Set.of("litescheduler-console", "litescheduler-it").contains(project) ? project : "";
        home = Path.of(root, this.project);
    }

    void requireProject() {
        if (project.isEmpty()) throw new ResponseStatusException(SERVICE_UNAVAILABLE, "尚未配置演示项目，压测不可用");
    }

    private Path file(String id) {
        return home.resolve("reports").resolve(UUID.fromString(id) + ".json");
    }

    void save(Map<String, Object> report) {
        write(file((String) report.get("runId")), report);
    }

    void write(Path path, Map<String, Object> value) {
        try {
            Files.createDirectories(path.getParent());
            Path next = Files.createTempFile(path.getParent(), "pending-", ".tmp");
            try {
                Files.write(next, json.writeValueAsBytes(value), StandardOpenOption.SYNC);
                Files.move(next, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(next);
            }
        } catch (IOException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "压测记录保存失败");
        }
    }

    Map<String, Object> read(Path path) {
        try {
            return json.readValue(Files.readAllBytes(path), new TypeReference<>() {});
        } catch (NoSuchFileException missing) {
            throw new ResponseStatusException(NOT_FOUND, "没有此压测记录");
        } catch (IOException | RuntimeException ex) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "压测记录无法读取");
        }
    }

    Map<String, Object> get(String id) {
        requireProject();
        var result = read(file(id));
        if (!id.equals(result.get("reportId")) || !id.equals(result.get("runId"))
                || result.get("finishedAt") == null || !(result.get("ok") instanceof Boolean)) {
            throw new ResponseStatusException(CONFLICT, "压测报告不完整");
        }
        return result;
    }

    @Override
    public boolean saved(String id) {
        try {
            var result = get(id);
            return id.equals(result.get("batchId")) && "cluster".equals(result.get("mode"))
                    && "COMPLETED".equals(result.get("phase")) && Boolean.TRUE.equals(result.get("stopped"))
                    && result.get("remaining") instanceof Number n && n.longValue() == 0
                    && com.xq.admin.batch.ClusterBatch.occurrencesResolved(result);
        } catch (RuntimeException e) {
            return false;
        }
    }

    List<Map<String, Object>> list(String mode, Boolean ok, Instant from, Instant to) {
        requireProject();
        try (var files = Files.list(home.resolve("reports"))) {
            return files.filter(p -> p.toString().endsWith(".json"))
                    .map(p -> get(p.getFileName().toString().replace(".json", "")))
                    .filter(r -> mode == null || mode.equals(r.get("mode")))
                    .filter(r -> ok == null || ok.equals(r.get("ok")))
                    .filter(r -> from == null || !started(r).isBefore(from))
                    .filter(r -> to == null || started(r).isBefore(to))
                    .sorted(Comparator.comparing(this::started).thenComparing(r -> r.get("runId").toString()).reversed())
                    .toList();
        } catch (NoSuchFileException ignored) {
            return List.of();
        } catch (IOException e) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "报告目录无法读取");
        }
    }

    private Instant started(Map<String, Object> report) {
        return Instant.parse((String) report.get("startedAt"));
    }
}
