package com.xq.admin.cluster.service.impl;

import com.xq.admin.cluster.ClusterData;
import com.xq.admin.cluster.ClusterData.Activity;
import com.xq.admin.cluster.ClusterData.Outbox;
import com.xq.admin.cluster.ClusterData.Snapshot;
import com.xq.admin.cluster.Compose;
import com.xq.admin.cluster.Compose.Action;
import com.xq.admin.cluster.Compose.Instance;
import com.xq.admin.cluster.InstanceProbes;
import com.xq.admin.cluster.InstanceProbes.Probe;
import com.xq.admin.cluster.enums.ClusterErrorCode;
import com.xq.admin.cluster.service.ClusterService;
import com.xq.admin.cluster.vo.Slot;
import com.xq.admin.cluster.vo.Executor;
import com.xq.admin.cluster.vo.Cluster;
import com.xq.admin.cluster.vo.Backlog;
import com.xq.admin.cluster.vo.Operation;
import com.xq.admin.common.TraceContext;
import com.xq.admin.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static com.xq.admin.cluster.InstanceProbes.QUEUE;

/** 并行采集实例状态，操作提交时重新验证节点身份并串行占用操作名额。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ClusterServiceImpl implements ClusterService {
    private final Compose compose;
    private final ClusterData db;
    private final InstanceProbes probes;
    private final Map<Instance, String> errors = new ConcurrentHashMap<>();
    private volatile Pending pending;

    private record Pending(Instance target, Action action, String oldId) {}

    /** {@inheritDoc} */
    @Override
    public Backlog queue() {
        CompletableFuture<Map<Instance, Probe>> runtime = observations(false);
        Outbox outbox = null;
        try {
            outbox = db.outbox();
        } catch (DataAccessException | TransactionException ignored) {
            log.debug("数据库不可用，仅展示消息队列采样");
        }
        Long ready = runtime.join().values().stream().map(Probe::readyMessages)
                .filter(Objects::nonNull).findFirst().orElse(null);
        return new Backlog(QUEUE, outbox == null ? null : outbox.pending(), outbox == null ? null : outbox.claimed(),
                ready, Instant.now(), outbox != null, ready != null);
    }

    private CompletableFuture<Map<Instance, Probe>> observations(boolean checkReadiness) {
        return CompletableFuture.supplyAsync(() -> compose.configured() ? probes.sample(checkReadiness) : Map.of(),
                TraceContext::start);
    }

    /** {@inheritDoc} */
    @Override
    public boolean isWritable() {
        return compose.configured() && probes.readyInstances().findFirst().isPresent();
    }

    /** {@inheritDoc} */
    @Override
    public Cluster cluster() {
        CompletableFuture<Map<Instance, Probe>> runtime = observations(true);
        CompletableFuture<Snapshot> data = CompletableFuture.supplyAsync(this::snapshot, TraceContext::start);
        Map<Instance, String> states = null;
        try {
            states = compose.states();
        } catch (BusinessException ignored) {
            log.debug("容器状态未知，仍展示节点和租约");
        }
        Snapshot snapshot = data.join();
        Map<Instance, Probe> samples = runtime.join();
        Pending active = pending;
        ArrayList<Slot> slots = new ArrayList<Slot>();
        HashSet<String> available = new HashSet<String>();
        for (Map.Entry<Instance, Probe> entry : samples.entrySet()) {
            Probe sample = entry.getValue();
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
        LinkedHashMap<String, Activity> history = new LinkedHashMap<String, Activity>();
        if (snapshot != null) {
            snapshot.activity().forEach(row -> history.put(row.executorId(), row));
        }
        ArrayList<Executor> result = new ArrayList<Executor>();
        samples.forEach((instance, sample) -> {
            if (sample.executorId() == null) {
                return;
            }
            Activity row = history.remove(sample.executorId());
            result.add(new Executor(instance.service, sample.executorId(), sample.consumerState(),
                    row == null ? null : row.lastClaimedAt(), runningCount(snapshot, row)));
        });
        history.values().forEach(row -> result.add(new Executor(null, row.executorId(), null,
                row.lastClaimedAt(), row.running())));
        return result;
    }

    private Long runningCount(Snapshot snapshot, Activity row) {
        if (snapshot == null) {
            return null;
        }
        return row == null ? 0L : row.running();
    }

    /** {@inheritDoc} */
    @Override
    public synchronized Operation submit(Instance target, Action action, String nodeId) {
        boolean start = action == Action.START;
        if (pending != null) {
            throw new BusinessException(ClusterErrorCode.BUSY);
        }
        Cluster latest = cluster();
        if (!latest.dockerAvailable()) {
            throw new BusinessException(ClusterErrorCode.DOCKER_OFFLINE);
        }
        Slot slot = latest.instances().get(target.ordinal());
        if (!start && !nodeId.equals(slot.nodeId())) {
            throw new BusinessException(ClusterErrorCode.NODE_CHANGED);
        }
        if (!slot.allowedActions().contains(action.command)) {
            throw new BusinessException(start ? ClusterErrorCode.CANNOT_START : ClusterErrorCode.CANNOT_STOP);
        }
        Pending operation = new Pending(target, action, slot.nodeId());
        errors.remove(target);
        pending = operation;
        TraceContext.start(() -> execute(operation));
        return new Operation(target.service, action.operation);
    }

    private void execute(Pending operation) {
        try {
            log.info("提交实例操作，实例={}，动作={}", operation.target, operation.action);
            compose.apply(operation.target, operation.action);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (System.nanoTime() < deadline) {
                String state = compose.states().get(operation.target);
                if (operation.action == Action.STOP) {
                    if (state == null || state.equals("exited")) {
                        return;
                    }
                } else if ("running".equals(state)) {
                    Probe sample = probes.probe(operation.target, true);
                    if (Boolean.TRUE.equals(sample.ready()) && !sample.nodeId().equals(operation.oldId)) {
                        return;
                    }
                }
                TimeUnit.SECONDS.sleep(1);
            }
            errors.put(operation.target, "等待实例状态变化超时，请重新检查");
        } catch (BusinessException ex) {
            errors.put(operation.target, "Docker 操作失败，请检查容器状态和端口");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            errors.put(operation.target, "操作中断，请重新检查");
        } finally {
            pending = null;
        }
    }
}
