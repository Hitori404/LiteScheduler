package com.xq.admin.benchmark.service.impl;

import com.xq.admin.batch.ClusterBatch;
import com.xq.admin.batch.ReportEvidence;
import com.xq.admin.benchmark.dto.BenchmarkCreateDTO;
import com.xq.admin.benchmark.enums.BenchmarkErrorCode;
import com.xq.admin.common.exception.BusinessException;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 在允许的项目目录内原子保存压测报告，独立校验清理所需的持久化证据。 */
@Component
class ReportStore implements ReportEvidence {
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
        if (project.isEmpty()) {
            throw new BusinessException(BenchmarkErrorCode.PROJECT_UNAVAILABLE);
        }
    }

    Path checkpoint() {
        return home.resolve("active.json");
    }

    Run restore() {
        Map<String, Object> state = read(checkpoint());
        BenchmarkCreateDTO params = json.convertValue(state.get("parameters"), BenchmarkCreateDTO.class);
        return new Run(state, params);
    }

    Path file(String id) {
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
            throw new BusinessException(BenchmarkErrorCode.REPORT_WRITE_FAILED, e);
        }
    }

    Map<String, Object> read(Path path) {
        try {
            return json.readValue(Files.readAllBytes(path), new TypeReference<>() {});
        } catch (NoSuchFileException missing) {
            throw new BusinessException(BenchmarkErrorCode.REPORT_NOT_FOUND, missing);
        } catch (IOException | RuntimeException ex) {
            throw new BusinessException(BenchmarkErrorCode.REPORT_READ_FAILED, ex);
        }
    }

    Map<String, Object> get(String id) {
        requireProject();
        Map<String, Object> result = read(file(id));
        if (!id.equals(result.get("reportId")) || !id.equals(result.get("runId"))
                || result.get("finishedAt") == null || !(result.get("ok") instanceof Boolean)) {
            throw new BusinessException(BenchmarkErrorCode.REPORT_INCOMPLETE);
        }
        return result;
    }

    /** {@inheritDoc} */
    @Override
    public boolean saved(String id) {
        try {
            Map<String, Object> result = get(id);
            return id.equals(result.get("batchId")) && "cluster".equals(result.get("mode"))
                    && "COMPLETED".equals(result.get("phase")) && Boolean.TRUE.equals(result.get("stopped"))
                    && result.get("remaining") instanceof Number n && n.longValue() == 0
                    && ClusterBatch.occurrencesResolved(result);
        } catch (BusinessException e) {
            return false;
        }
    }

    List<Map<String, Object>> list(String mode, Boolean ok, Instant from, Instant to) {
        requireProject();
        try (Stream<Path> files = Files.list(home.resolve("reports"))) {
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
            throw new BusinessException(BenchmarkErrorCode.REPORT_LIST_FAILED, e);
        }
    }

    private Instant started(Map<String, Object> report) {
        return Instant.parse((String) report.get("startedAt"));
    }
}
