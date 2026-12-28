package com.xq.admin.benchmark.service.impl;

import com.xq.admin.batch.ClusterBatch;
import com.xq.admin.benchmark.dto.BenchmarkCreateDTO;
import com.xq.admin.benchmark.dto.ReportQueryDTO;
import com.xq.admin.benchmark.enums.BenchmarkErrorCode;
import com.xq.admin.benchmark.service.BenchmarkService;
import com.xq.admin.benchmark.vo.ReportPageVO;
import com.xq.admin.common.TraceContext;
import com.xq.admin.common.exception.BusinessException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.REQUEST_TIMEOUT;

/** 管理压测生命周期。当前集群落盘检查点，重启只恢复跟踪，避免再次登记同一批任务。 */
@Service
@Slf4j
@RequiredArgsConstructor
class BenchmarkServiceImpl implements BenchmarkService {
    private final ReportStore reports;
    private final ClusterBatch batch;
    private final IsolatedBenchmark isolated;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final CountDownLatch shutdown = new CountDownLatch(1);

    @PostConstruct
    void recover() {
        if (reports.project.isEmpty() || !Files.isRegularFile(reports.checkpoint())) {
            return;
        }
        Run run = reports.restore();
        if (!Files.exists(reports.file(run.id))) {
            launch(run, false);
        }
    }

    @PreDestroy
    void shutdown() {
        shutdown.countDown();
    }

    // 与终态保存互斥，防止迟到的采样覆盖已完成的运行。
    private void checkpoint(Run run) {
        synchronized (run) {
            if (!run.finished) {
                reports.write(reports.checkpoint(), run.snapshot());
            }
        }
    }

    /** {@inheritDoc} 检查在途实验与登记新实验必须串行执行。 */
    @Override
    public synchronized Map<String, Object> start(BenchmarkCreateDTO request) {
        reports.requireProject();
        validate(request);
        Run run = new Run(request, reports);
        for (Run existing : runs.values()) {
            if (existing.cluster == run.cluster && !existing.finished) {
                throw new BusinessException(BenchmarkErrorCode.ALREADY_RUNNING, "正在压测，运行编号 " + existing.id);
            }
        }
        if (run.cluster) {
            checkpoint(run);
        }
        return launch(run, true);
    }

    private Map<String, Object> launch(Run run, boolean create) {
        runs.put(run.id, run);
        Map<String, Object> initial = run.snapshot();
        TraceContext.start(() -> {
            log.info("开始跟踪压测 runId={} mode={} create={}", run.id, run.parameters.mode(), create);
            if (run.cluster) {
                track(run, create);
            } else {
                isolated.execute(run);
            }
            if (run.finished && run.snapshot().containsKey("reportId")) {
                runs.remove(run.id);
                log.info("压测报告已保存 runId={}", run.id);
            }
        });
        return initial;
    }

    // 对无法确定结果的写请求仅重新读取状态。暂停请求失败后，必须等待用户再次明确提交。
    private void track(Run run, boolean first) {
        Map<String, Object> initial = run.snapshot();
        String startError = (String) initial.get("error");
        String stopError = "STOPPING".equals(initial.get("phase"))
                ? Objects.toString(initial.get("error"), "暂停结果待核对，请先刷新确认") : null;
        while (!run.finished && shutdown.getCount() != 0) {
            boolean starting = first;
            boolean stopping = false;
            try {
                Map<String, Object> sample;
                if (first) {
                    first = false;
                    sample = batch.start(run.id, run.parameters.count(), run.parameters.cronExpression());
                } else {
                    sample = batch.sample(run.id);
                }
                starting = false;
                if (run.takeStopRequest() && !Boolean.TRUE.equals(sample.get("stopped"))) {
                    stopping = true;
                    sample = batch.stop(run.id);
                    stopping = false;
                    stopError = null;
                }
                boolean stopped = Boolean.TRUE.equals(sample.get("stopped"));
                LinkedHashMap<String, Object> current = new LinkedHashMap<>(sample);
                current.put("error", stopped ? null : stopError);
                current.put("canStop", !stopped);
                run.update(stopped ? "DRAINING" : "RUNNING", current);
                checkpoint(run);
                if (stopped && sample.get("remaining") instanceof Number n && n.longValue() == 0) {
                    run.finish(reports, "COMPLETED", null);
                    return;
                }
            } catch (RuntimeException error) {
                if (starting && error instanceof ResponseStatusException e && e.getStatusCode().is4xxClientError()
                        && !e.getStatusCode().equals(REQUEST_TIMEOUT) && !e.getStatusCode().equals(NOT_FOUND)) {
                    run.finish(reports, "FAILED", "启动失败。" + detail(error));
                    return;
                }
                String phase = (String) run.snapshot().get("phase");
                if (stopping) {
                    stopError = "暂停结果待核对，请先刷新确认。" + detail(error);
                }
                String message = "采样失败，正在重新核对批次。" + detail(error);
                if ("STARTING".equals(phase)) {
                    if (startError == null) {
                        startError = "登记结果待核对，请先刷新确认。" + detail(error);
                    }
                    message = startError;
                }
                run.update(phase, Map.of("canStop", false, "error", stopError != null ? stopError : message));
            }
            try {
                if (shutdown.await(1, TimeUnit.SECONDS)) {
                    return;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private String detail(RuntimeException error) {
        if (error instanceof BusinessException failure) {
            return failure.getMessage();
        }
        return error instanceof ResponseStatusException e && e.getReason() != null
                ? e.getReason() : "请求失败";
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> snapshot(UUID id) {
        Run run = runs.get(id.toString());
        return run != null ? run.snapshot() : reports.get(id.toString());
    }

    /** {@inheritDoc} */
    @Override
    public Optional<Map<String, Object>> awaitSnapshot(UUID id, Object sequence) throws InterruptedException {
        if (shutdown.getCount() == 0) {
            return Optional.empty();
        }
        Run run = runs.get(id.toString());
        if (run == null) {
            return Optional.of(snapshot(id));
        }
        synchronized (run) {
            if (run.snapshot().get("sequence").equals(sequence)) {
                run.wait(10_000);
            }
            return shutdown.getCount() == 0 ? Optional.empty() : Optional.of(run.snapshot());
        }
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> active(String mode) {
        return runs.values().stream().filter(run -> !run.finished && mode.equals(run.parameters.mode()))
                .findFirst().map(Run::snapshot).orElse(Map.of());
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> stop(UUID id) {
        Run run = runs.get(id.toString());
        if (run != null) {
            run.stop();
            if (run.cluster) {
                checkpoint(run);
            } else {
                isolated.cancel(run);
            }
        }
        return snapshot(id);
    }

    /** {@inheritDoc} */
    @Override
    public ReportPageVO list(ReportQueryDTO query) {
        if (query.page() < 1 || query.size() < 1 || query.size() > 100
                || query.mode() != null && !Set.of("cluster", "isolated").contains(query.mode())
                || query.from() != null && query.to() != null && !query.from().isBefore(query.to())) {
            throw new BusinessException(BenchmarkErrorCode.INVALID_FILTER);
        }
        List<Map<String, Object>> rows = reports.list(query.mode(), query.ok(), query.from(), query.to());
        List<Map<String, Object>> items = rows.stream()
                .skip((query.page() - 1L) * query.size()).limit(query.size()).toList();
        items.forEach(row -> row.remove("rounds"));
        return new ReportPageVO(query.page(), query.size(), items, rows.size());
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> report(UUID id) {
        Map<String, Object> row = reports.get(id.toString());
        if (row.containsKey("batchId") && !"FAILED".equals(row.get("phase"))) {
            try {
                Map<String, Object> current = batch.sample(id.toString());
                for (String key : List.of("cleaned", "cleanupAllowed", "cleanupReason", "counts")) {
                    row.put(key, current.get(key));
                }
            } catch (RuntimeException e) {
                log.warn("无法核实批次实时状态，禁止清理 runId={}", id);
                row.put("cleanupAllowed", false);
                row.put("cleanupReason", "无法核实当前批次状态");
            }
        }
        return row;
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> clean(UUID id) {
        if (!reports.saved(id.toString())) {
            throw new BusinessException(BenchmarkErrorCode.CLEANUP_BLOCKED);
        }
        Map<String, Object> status = report(id);
        if (!Boolean.TRUE.equals(status.get("cleaned")) && !Boolean.TRUE.equals(status.get("cleanupAllowed"))) {
            throw new BusinessException(BenchmarkErrorCode.CLEANUP_BLOCKED, (String) status.get("cleanupReason"));
        }
        Map<String, Object> result = batch.clean(id.toString(), id.toString());
        status.put("cleaned", true);
        status.put("cleanupAllowed", false);
        status.put("cleanupReason", "明细已清理");
        reports.save(status);
        log.info("压测批次明细已清理 runId={}", id);
        return result;
    }

    private void validate(BenchmarkCreateDTO params) {
        if ("cluster".equals(params.mode())) {
            positive(params.count(), 500);
            String cron = params.cronExpression();
            if (params.fieldCount() != 3 || cron == null || cron.length() > 128 || cron.split("\\s+").length != 6
                    || !CronExpression.isValidExpression(cron)
                    || CronExpression.parse(cron).next(ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))) == null) {
                throw new BusinessException(BenchmarkErrorCode.INVALID_CRON);
            }
            return;
        }

        List<Integer> intervals = params.intervals();
        if (!"isolated".equals(params.mode()) || params.fieldCount() != 6 || intervals == null
                || intervals.isEmpty() || intervals.size() > 10) {
            throw new BusinessException(BenchmarkErrorCode.INVALID_PARAMETERS);
        }
        positive(params.seconds(), 3600);
        positive(params.timeout(), 7200);
        Set<Integer> values = new LinkedHashSet<>();
        for (Integer interval : intervals) {
            positive(interval, 60_000);
            values.add(interval);
        }
        if (params.timeout() < params.seconds() + 2 || values.size() != intervals.size()) {
            throw new BusinessException(BenchmarkErrorCode.INVALID_INTERVAL);
        }
        positive(params.count(), 10_000);
        positive(params.rounds(), 100);
    }

    private void positive(Integer value, int max) {
        if (value == null || value < 1 || value > max) {
            throw new BusinessException(BenchmarkErrorCode.INVALID_SCALE, "压测规模参数须为 1 至 " + max + " 的整数");
        }
    }
}
