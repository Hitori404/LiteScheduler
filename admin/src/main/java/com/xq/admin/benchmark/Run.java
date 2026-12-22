package com.xq.admin.benchmark;

import java.time.Instant;
import java.util.*;

final class Run {
    final String id;
    final Map<String, Object> parameters;
    final boolean cluster;
    private final Map<String, Object> state = new LinkedHashMap<>();
    volatile boolean stopRequested;
    volatile boolean finished;

    @SuppressWarnings("unchecked")
    Run(Map<String, Object> checkpoint) {
        id = UUID.fromString((String) checkpoint.get("runId")).toString();
        parameters = (Map<String, Object>) checkpoint.get("parameters");
        cluster = true;
        state.putAll(checkpoint);
        state.put("canStop", false);
        advance();
    }

    Run(Map<String, Object> parameters, ReportStore store) {
        this.id = UUID.randomUUID().toString();
        this.parameters = parameters;
        this.cluster = parameters.get("mode").equals("cluster");
        state.put("runId", id);
        state.put("mode", parameters.get("mode"));
        state.put("parameters", parameters);
        state.put("startedAt", Instant.now().toString());
        state.put("canStop", !cluster);
        state.put("cleanupAllowed", false);
        state.put("rounds", List.of());
        state.put("environment", Map.of("project", store.project, "image", store.project + ":console"));
        state.put("units", Map.of("interval", "ms", "startP99", "ms", "drainMs", "ms", "completedPerSecond", "1/s"));
        if (cluster) state.put("batchId", id);
        update("STARTING", Map.of());
    }

    synchronized Map<String, Object> snapshot() {
        return new LinkedHashMap<>(state);
    }

    synchronized void update(String phase, Map<String, Object> sample) {
        if (finished) return;
        state.putAll(sample);
        if (cluster && sample.get("backlog") instanceof Number backlog) {
            long peak = ((Number) state.getOrDefault("peakBacklog", 0)).longValue();
            state.put("peakBacklog", Math.max(peak, backlog.longValue()));
            if (sample.get("shardsByNode") instanceof Map<?, ?> shards) {
                @SuppressWarnings("unchecked")
                var history = new ArrayList<>((List<Map<String, Object>>) state.getOrDefault("clusterSamples", List.of()));
                int size = history.size();
                // 同一分配方案保留首尾两个采样点，以便对照每次扩缩容前后。
                if (size >= 2 && shards.equals(history.get(size - 1).get("shardsByNode"))
                        && shards.equals(history.get(size - 2).get("shardsByNode"))) {
                    history.removeLast();
                }
                history.add(Map.of("sampledAt", sample.get("sampledAt"), "nodes", sample.get("nodes"),
                        "shardsByNode", shards, "backlog", backlog,
                        "completedPerSecond", sample.get("completedPerSecond")));
                if (history.size() > 60) history.removeFirst();
                state.put("clusterSamples", history);
            }
        }
        if (stopRequested) {
            state.put("canStop", false);
            if (!phase.equals("DRAINING")) phase = "STOPPING";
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
        if (!phase.equals("COMPLETED")) state.put("ok", false);
        advance();
        state.put("reportId", id);
        try {
            store.save(state);
        } catch (RuntimeException e) {
            state.remove("reportId");
            state.put("ok", false);
            state.put("phase", "FAILED");
            state.put("error", "报告保存失败，禁止清理明细");
            state.put("cleanupAllowed", false);
        }
        finished = true;
    }
}
