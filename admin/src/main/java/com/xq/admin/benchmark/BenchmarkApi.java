package com.xq.admin.benchmark;

import com.xq.admin.batch.ClusterBatch;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.scheduling.support.CronExpression;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
class BenchmarkApi {
    private final ReportStore reports;
    private final ClusterBatch batch;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();

    private final IsolatedBenchmark isolated;
    private final Path checkpoint;
    private volatile boolean closing;

    BenchmarkApi(ReportStore reports, ClusterBatch batch, IsolatedBenchmark isolated) {
        this.isolated = isolated;
        this.reports = reports;
        this.batch = batch;
        this.checkpoint = reports.home.resolve("active.json");
    }

    @PostConstruct
    void recover() {
        if (reports.project.isEmpty() || !Files.isRegularFile(checkpoint)) return;
        var run = new Run(reports.read(checkpoint));
        if (!Files.exists(reports.home.resolve("reports").resolve(run.id + ".json"))) {
            launch(run, false);
        }
    }

    @PreDestroy
    void shutdown() {
        closing = true;
    }

    private void checkpoint(Run run) {
        synchronized (run) {
            if (!run.finished) reports.write(checkpoint, run.snapshot());
        }
    }

    @PostMapping("/benchmarks")
    @ResponseStatus(ACCEPTED)
    synchronized Map<String, Object> start(@RequestBody JsonNode params) {
        reports.requireProject();
        var run = new Run(validate(params), reports);
        for (var existing : runs.values()) {
            if (existing.cluster == run.cluster && !existing.finished) {
                throw new ResponseStatusException(CONFLICT, "正在压测，运行编号 " + existing.id);
            }
        }
        if (run.cluster) checkpoint(run);
        return launch(run, true);
    }

    private Map<String, Object> launch(Run run, boolean create) {
        runs.put(run.id, run);
        var initial = run.snapshot();
        Thread.startVirtualThread(() -> {
            if (run.cluster) track(run, create);
            else isolated.execute(run);
            if (run.finished && run.snapshot().containsKey("reportId")) runs.remove(run.id);
        });
        return initial;
    }

    private void track(Run run, boolean first) {
        var initial = run.snapshot();
        String startError = (String) initial.get("error");
        String stopError = "STOPPING".equals(initial.get("phase"))
                ? Objects.toString(initial.get("error"), "暂停结果待核对，请先刷新确认") : null;
        while (!run.finished && !closing) {
            boolean starting = first;
            boolean stopping = false;
            try {
                Map<String, Object> sample;
                if (first) {
                    first = false;
                    sample = batch.start(run.id, (int) run.parameters.get("count"), (String) run.parameters.get("cronExpression"));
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
                var current = new LinkedHashMap<>(sample);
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
                if (stopping) stopError = "暂停结果待核对，请先刷新确认。" + detail(error);
                String message = "采样失败，正在重新核对批次。" + detail(error);
                if ("STARTING".equals(phase)) {
                    if (startError == null) startError = "登记结果待核对，请先刷新确认。" + detail(error);
                    message = startError;
                }
                run.update(phase, Map.of("canStop", false, "error", stopError != null ? stopError : message));
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private String detail(RuntimeException error) {
        return error instanceof ResponseStatusException e && e.getReason() != null
                ? e.getReason() : "请求失败";
    }

    @GetMapping("/benchmarks/{id}")
    Map<String, Object> snapshot(@PathVariable UUID id) {
        var run = runs.get(id.toString());
        return run != null ? run.snapshot() : reports.get(id.toString());
    }

    @GetMapping("/benchmarks")
    Map<String, Object> active(@RequestParam String mode) {
        return runs.values().stream().filter(run -> !run.finished && mode.equals(run.parameters.get("mode")))
                .findFirst().map(Run::snapshot).orElse(Map.of());
    }

    @PostMapping("/benchmarks/{id}/stop")
    @ResponseStatus(ACCEPTED)
    Map<String, Object> stop(@PathVariable UUID id) {
        var run = runs.get(id.toString());
        if (run != null) {
            run.stop();
            if (run.cluster) checkpoint(run);
            else isolated.cancel(run);
        }
        return snapshot(id);
    }

    @GetMapping(value = "/benchmarks/{id}/events", produces = "text/event-stream")
    SseEmitter events(@PathVariable UUID id) {
        var initial = snapshot(id);
        var stream = new SseEmitter(0L);
        Thread.startVirtualThread(() -> {
            var event = initial;
            try {
                Object last = null;
                while (!closing) {
                    Object sequence = event.get("sequence");
                    if (sequence.equals(last)) stream.send(SseEmitter.event().comment("ping"));
                    else stream.send(SseEmitter.event().id(sequence.toString()).data(event));
                    last = sequence;
                    if (event.containsKey("finishedAt")) break;
                    var run = runs.get(id.toString());
                    if (run == null) {
                        event = snapshot(id);
                    } else {
                        synchronized (run) {
                            if (run.snapshot().get("sequence").equals(sequence)) run.wait(10000);
                            event = run.snapshot();
                        }
                    }
                }
                stream.complete();
            } catch (IOException | InterruptedException | RuntimeException closed) {
                stream.completeWithError(closed);
            }
        });
        return stream;
    }

    @GetMapping("/reports")
    Map<String, Object> list(@RequestParam(required=false) String mode, @RequestParam(required=false) Boolean ok,
                             @RequestParam(required=false) Instant from, @RequestParam(required=false) Instant to,
                             @RequestParam(defaultValue="1") int page, @RequestParam(defaultValue="20") int size) {
        if (page < 1 || size < 1 || size > 100 || mode != null && !Set.of("cluster", "isolated").contains(mode)
                || from != null && to != null && !from.isBefore(to)) {
            throw new ResponseStatusException(BAD_REQUEST, "报告筛选或分页参数错误");
        }
        var rows = reports.list(mode, ok, from, to);
        var items = rows.stream().skip((page - 1L) * size).limit(size).peek(row -> row.remove("rounds")).toList();
        return Map.of("page", page, "size", size, "items", items, "total", rows.size());
    }

    @GetMapping("/reports/{id}")
    Map<String, Object> report(@PathVariable UUID id) {
        var row = reports.get(id.toString());
        if (row.containsKey("batchId") && !"FAILED".equals(row.get("phase"))) {
            try {
                var current = batch.sample(id.toString());
                for (var key : List.of("cleaned", "cleanupAllowed", "cleanupReason", "counts")) {
                    row.put(key, current.get(key));
                }
            } catch (RuntimeException e) {
                row.put("cleanupAllowed", false);
                row.put("cleanupReason", "无法核实当前批次状态");
            }
        }
        return row;
    }

    @DeleteMapping("/batches/{id}/details")
    Map<String, Object> clean(@PathVariable UUID id) {
        if (!reports.saved(id.toString())) throw new ResponseStatusException(CONFLICT, "尚未核实本批次报告");
        var status = report(id);
        if (!Boolean.TRUE.equals(status.get("cleaned")) && !Boolean.TRUE.equals(status.get("cleanupAllowed"))) {
            throw new ResponseStatusException(CONFLICT, (String) status.get("cleanupReason"));
        }
        var result = batch.clean(id.toString(), id.toString());
        status.put("cleaned", true);
        status.put("cleanupAllowed", false);
        status.put("cleanupReason", "明细已清理");
        reports.save(status);
        return result;
    }

    private Map<String, Object> validate(JsonNode params) {
        String mode = params.path("mode").asString("");
        if ("cluster".equals(mode)) {
            int count = positive(params.path("count"), 500);
            String cron = params.path("cronExpression").asString("").strip();
            if (params.size() != 3 || cron.length() > 128 || cron.split("\\s+").length != 6
                    || !CronExpression.isValidExpression(cron)
                    || CronExpression.parse(cron).next(ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))) == null) {
                throw new ResponseStatusException(BAD_REQUEST, "请提供有效的六段 Cron 和任务数");
            }
            return Map.of("mode", mode, "count", count, "cronExpression", cron);
        }
        JsonNode intervals = params.path("intervals");
        if (!"isolated".equals(mode) || params.size() != 6 || !intervals.isArray()
                || intervals.isEmpty() || intervals.size() > 10) {
            throw new ResponseStatusException(BAD_REQUEST, "请核对压测模式和参数，分发间隔限 1 至 10 档");
        }
        int seconds = positive(params.path("seconds"), 3600);
        int timeout = positive(params.path("timeout"), 7200);
        var values = new LinkedHashSet<Integer>();
        for (var interval : intervals) values.add(positive(interval, 60000));
        if (timeout < seconds + 2 || values.size() != intervals.size()) {
            throw new ResponseStatusException(BAD_REQUEST, "超时至少比到期窗口多两秒，间隔不能重复");
        }
        return Map.of("mode", mode, "count", positive(params.path("count"), 10000),
                "rounds", positive(params.path("rounds"), 100),
                "timeout", timeout, "seconds", seconds, "intervals", List.copyOf(values));
    }

    private int positive(JsonNode value, int max) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 1 || value.intValue() > max) {
            throw new ResponseStatusException(BAD_REQUEST, "压测规模参数须为 1 至 " + max + " 的整数");
        }
        return value.intValue();
    }
}
