package com.xq.admin.benchmark.service.impl;

import com.xq.admin.benchmark.dto.BenchmarkCreateDTO;
import lombok.extern.slf4j.Slf4j;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 单场实验的可变状态。序列递增、快照和终态持久化共用同一监视器，避免 SSE 读取半成品。 */
@Slf4j
final class Run {
    final String id;
    final BenchmarkCreateDTO parameters;
    final boolean cluster;
    private final Map<String, Object> state = new LinkedHashMap<>();
    volatile boolean stopRequested;
    volatile boolean finished;

    Run(Map<String, Object> checkpoint, BenchmarkCreateDTO parameters) {
        id = UUID.fromString((String) checkpoint.get("runId")).toString();
        this.parameters = parameters;
        cluster = true;
        state.putAll(checkpoint);
        state.put("canStop", false);
        advance();
    }

    Run(BenchmarkCreateDTO parameters, ReportStore store) {
        this.id = UUID.randomUUID().toString();
        this.parameters = parameters;
        this.cluster = parameters.mode().equals("cluster");
        state.put("runId", id);
        state.put("mode", parameters.mode());
        state.put("parameters", parameters);
        state.put("startedAt", Instant.now().toString());
        state.put("canStop", !cluster);
        state.put("cleanupAllowed", false);
        state.put("rounds", List.of());
        state.put("environment", Map.of("project", store.project, "image", store.project + ":console"));
        state.put("units", Map.of("interval", "ms", "startP99", "ms", "drainMs", "ms", "completedPerSecond", "1/s"));
        if (cluster) {
            state.put("batchId", id);
        }
        update("STARTING", Map.of());
    }

    synchronized Map<String, Object> snapshot() {
        return new LinkedHashMap<>(state);
    }

    synchronized void update(String phase, Map<String, Object> sample) {
        if (finished) {
            return;
        }
        state.putAll(sample);
        if (cluster && sample.get("backlog") instanceof Number backlog) {
            long peak = ((Number) state.getOrDefault("peakBacklog", 0)).longValue();
            state.put("peakBacklog", Math.max(peak, backlog.longValue()));
            if (sample.get("shardsByNode") instanceof Map<?, ?> shards) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> history = new ArrayList<>(
                        (List<Map<String, Object>>) state.getOrDefault("clusterSamples", List.of()));
                int size = history.size();
                // 同一分配方案保留首尾两个采样点，以便对照每次扩缩容前后。
                if (size >= 2 && shards.equals(history.get(size - 1).get("shardsByNode"))
                        && shards.equals(history.get(size - 2).get("shardsByNode"))) {
                    history.removeLast();
                }
                history.add(Map.of("sampledAt", sample.get("sampledAt"), "nodes", sample.get("nodes"),
                        "shardsByNode", shards, "backlog", backlog,
                        "completedPerSecond", sample.get("completedPerSecond")));
                if (history.size() > 60) {
                    history.removeFirst();
                }
                state.put("clusterSamples", history);
            }
        }
        if (stopRequested) {
            state.put("canStop", false);
            if (!phase.equals("DRAINING")) {
                phase = "STOPPING";
            }
        }
        state.put("phase", phase);
        advance();
    }

    private synchronized void advance() {
        state.put("sampledAt", Instant.now().toString());
        state.put("sequence", ((Number) state.getOrDefault("sequence", 0)).longValue() + 1);
        notifyAll();
    }

    synchronized boolean takeStopRequest() {
        boolean pending = stopRequested;
        stopRequested = false;
        return pending;
    }

    synchronized void stop() {
        if (!finished && Boolean.TRUE.equals(state.get("canStop"))) {
            stopRequested = true;
            update("STOPPING", Map.of("canStop", false));
        }
    }

    synchronized void finish(ReportStore store, String phase, String error) {
        state.put("phase", phase);
        state.put("canStop", false);
        state.put("finishedAt", Instant.now().toString());
        state.put("error", error);
        if (!phase.equals("COMPLETED")) {
            state.put("ok", false);
        }
        advance();
        state.put("reportId", id);
        try {
            store.save(state);
        } catch (RuntimeException e) {
            log.error("压测终态写入失败，禁止清理明细 runId={}", id, e);
            state.remove("reportId");
            state.put("ok", false);
            state.put("phase", "FAILED");
            state.put("error", "报告保存失败，禁止清理明细");
            state.put("cleanupAllowed", false);
        }
        finished = true;
    }
}
