package com.xq.admin.cluster;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static com.xq.admin.cluster.Compose.*;
import static com.xq.admin.cluster.ClusterData.*;
import static com.xq.admin.cluster.InstanceProbes.*;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
class ClusterApi {
    private final Compose compose;
    private final ClusterData db;
    private final InstanceProbes probes;
    private final Map<Instance, String> errors = new ConcurrentHashMap<>();
    private volatile Pending pending;

    ClusterApi(Compose compose, ClusterData db, InstanceProbes probes) {
        this.compose = compose;
        this.db = db;
        this.probes = probes;
    }

    record Pending(Instance target, Action action, String oldId) {}
    record Slot(String name, int port, String containerState, Boolean reachable, Boolean ready, String nodeId,
                String operation, String operationError, List<String> allowedActions) {}
    record Executor(String instance, String executorId, String consumerState, Instant lastClaimedAt, Long running) {}
    record Cluster(Instant sampledAt, boolean writable, boolean dockerAvailable, boolean databaseAvailable,
                   List<Slot> instances, List<Node> nodes, Leader leader, List<Shard> shards, List<Executor> executors) {}
    record Backlog(String queue, Long pending, Long claimed, Long readyMessages, Instant sampledAt,
                   boolean databaseAvailable, boolean queueAvailable) {}

    @GetMapping("/monitor/queue")
    Backlog queue() {
        var runtime = observations(false);
        Outbox outbox = null;
        try {
            outbox = db.outbox();
        } catch (DataAccessException | TransactionException ignored) {
            // The queue remains independently observable.
        }
        Long ready = runtime.join().values().stream().map(Probe::readyMessages)
                .filter(Objects::nonNull).findFirst().orElse(null);
        return new Backlog(QUEUE, outbox == null ? null : outbox.pending(), outbox == null ? null : outbox.claimed(),
                ready, Instant.now(), outbox != null, ready != null);
    }

    private CompletableFuture<Map<Instance, Probe>> observations(boolean checkReadiness) {
        return CompletableFuture.supplyAsync(() -> compose.configured() ? probes.sample(checkReadiness) : Map.of(),
                Thread::startVirtualThread);
    }

    @GetMapping("/cluster/writable")
    Map<String, Boolean> writable() {
        return Map.of("writable", compose.configured() && probes.readyInstances().findFirst().isPresent());
    }

    @GetMapping("/cluster")
    Cluster cluster() {
        var runtime = observations(true);
        var data = CompletableFuture.supplyAsync(this::snapshot, Thread::startVirtualThread);
        Map<Instance, String> states = null;
        try {
            states = compose.states();
        } catch (ResponseStatusException ignored) {
            // Docker is optional for displaying leases, historical activity and live HTTP samples.
        }
        Snapshot snapshot = data.join();
        var samples = runtime.join();
        var active = pending;
        var slots = new ArrayList<Slot>();
        var available = new HashSet<String>();
        for (var entry : samples.entrySet()) {
            var sample = entry.getValue();
            if (Boolean.TRUE.equals(sample.ready()) && snapshot != null && snapshot.alive(sample.nodeId())
                    && (states == null || "running".equals(states.get(entry.getKey())))) {
                available.add(sample.nodeId());
            }
        }
        for (Instance instance : Instance.values()) {
            String state = states == null ? "unknown" : states.getOrDefault(instance, "absent");
            Probe probe = samples.get(instance);
            String id = probe == null ? null : probe.nodeId();
            String operation = active != null && active.target == instance ? active.action.operation : null;
            List<String> allowed = List.of();
            if (active == null && probe != null) {
                if ((state.equals("absent") || state.equals("exited")) && !probe.reachable()) {
                    allowed = List.of("start");
                } else if (state.equals("running") && id != null && snapshot != null && snapshot.alive(id)
                        && available.stream().anyMatch(peer -> !peer.equals(id))) {
                    allowed = List.of("stop", "restart");
                }
            }
            slots.add(new Slot(instance.service, instance.port, state, probe == null ? null : probe.reachable(),
                    probe == null ? null : probe.ready(), id, operation, errors.get(instance), allowed));
        }
        return new Cluster(snapshot == null ? Instant.now() : snapshot.sampledAt(), !available.isEmpty(),
                states != null, snapshot != null, slots, snapshot == null ? List.of() : snapshot.nodes(),
                snapshot == null ? null : snapshot.leader(), snapshot == null ? List.of() : snapshot.shards(),
                executors(samples, snapshot));
    }

    private Snapshot snapshot() {
        try {
            return db.snapshot();
        } catch (DataAccessException | TransactionException ignored) {
            return null;
        }
    }

    private List<Executor> executors(Map<Instance, Probe> samples, Snapshot snapshot) {
        var history = new LinkedHashMap<String, Activity>();
        if (snapshot != null) snapshot.activity().forEach(row -> history.put(row.executorId(), row));
        var result = new ArrayList<Executor>();
        samples.forEach((instance, sample) -> {
            if (sample.executorId() == null) return;
            Activity row = history.remove(sample.executorId());
            result.add(new Executor(instance.service, sample.executorId(), sample.consumerState(),
                    row == null ? null : row.lastClaimedAt(), snapshot == null ? null : row == null ? 0 : row.running()));
        });
        history.values().forEach(row -> result.add(new Executor(null, row.executorId(), null,
                row.lastClaimedAt(), row.running())));
        return result;
    }

    @PostMapping("/instances/{instance}/actions")
    @ResponseStatus(ACCEPTED)
    synchronized Map<String,String> submit(@PathVariable String instance, @RequestBody JsonNode body,
                                          HttpServletRequest request) {
        Instance target = Instance.require(instance);
        Action action = Action.require(body.path("action").asString(null));
        boolean start = action == Action.START;
        if (!request.getRequestURI().equals("/api/instances/" + target.service + "/actions")
                || request.getQueryString() != null || body.size() != (start ? 1 : 2)
                || !start && (!body.path("nodeId").isString() || body.path("nodeId").asString().isBlank())) {
            throw new ResponseStatusException(BAD_REQUEST, "参数无效，停止和重启必须确认节点编号");
        }
        if (pending != null) throw new ResponseStatusException(CONFLICT, "上一次实例操作尚未完成");
        Cluster latest = cluster();
        if (!latest.dockerAvailable) throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Docker 暂不可用");
        Slot slot = latest.instances.get(target.ordinal());
        if (!start && !body.path("nodeId").asString().equals(slot.nodeId)) {
            throw new ResponseStatusException(CONFLICT, "节点身份已变化，请重新确认");
        }
        if (!slot.allowedActions.contains(action.command)) {
            throw new ResponseStatusException(CONFLICT, start ? "实例不可启动" : "无法确认其他可用实例或目标心跳");
        }
        var operation = new Pending(target, action, slot.nodeId);
        errors.remove(target);
        pending = operation;
        Thread.startVirtualThread(() -> execute(operation));
        return Map.of("instance", target.service, "operation", action.operation);
    }

    private void execute(Pending operation) {
        try {
            compose.apply(operation.target, operation.action);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (System.nanoTime() < deadline) {
                var state = compose.states().get(operation.target);
                if (operation.action == Action.STOP) {
                    if (state == null || state.equals("exited")) return;
                } else if ("running".equals(state)) {
                    Probe sample = probes.probe(operation.target, true);
                    if (Boolean.TRUE.equals(sample.ready()) && !sample.nodeId().equals(operation.oldId)) return;
                }
                Thread.sleep(1000);
            }
            errors.put(operation.target, "等待实例状态变化超时，请重新检查");
        } catch (ResponseStatusException ex) {
            errors.put(operation.target, "Docker 操作失败，请检查容器状态和端口");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            errors.put(operation.target, "操作中断，请重新检查");
        } finally {
            pending = null;
        }
    }
}
