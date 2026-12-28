package com.xq.admin.batch.service.impl;

import com.xq.admin.SchedulerGateway;
import com.xq.admin.batch.ClusterBatch;
import com.xq.admin.batch.ReportEvidence;
import com.xq.admin.batch.mapper.ClusterBatchMapper;
import com.xq.admin.batch.mapper.ClusterBatchMapper.Attempts;
import com.xq.admin.batch.mapper.ClusterBatchMapper.Batch;
import com.xq.admin.batch.mapper.ClusterBatchMapper.Execution;
import com.xq.admin.batch.mapper.ClusterBatchMapper.Job;
import com.xq.admin.batch.mapper.ClusterBatchMapper.Messages;
import com.xq.admin.batch.mapper.ClusterBatchMapper.NodeShards;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 通过调度实例发起写操作，所有批次统计在同一只读快照中完成。 */
@Service
class ClusterBatchImpl implements ClusterBatch {
    private final SchedulerGateway gateway;
    private final ClusterBatchMapper mapper;
    private final TransactionTemplate snapshot;
    private final ObjectProvider<ReportEvidence> evidence;
    private final ObjectMapper json;
    private final String token;
    private final int leaseSeconds;

    ClusterBatchImpl(SchedulerGateway gateway, ClusterBatchMapper mapper, PlatformTransactionManager transactions,
                        ObjectProvider<ReportEvidence> evidence, ObjectMapper json, @Value("${console.token:}") String token,
                        @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds) {
        this.gateway = gateway;
        this.mapper = mapper;
        this.snapshot = new TransactionTemplate(transactions);
        this.snapshot.setReadOnly(true);
        this.evidence = evidence;
        this.json = json;
        this.token = token;
        this.leaseSeconds = leaseSeconds;
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> start(String id, int count, String cronExpression) {
        gateway.call("POST", "/benchmark-batches", new BatchRegistration(id, count, cronExpression));
        return sample(id);
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> stop(String id) {
        gateway.call("POST", path(id) + "/stop", null);
        return sample(id);
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> clean(String id, String reportId) {
        if (!id.equals(reportId) || !saved(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "未核实本批次的持久化报告");
        }
        Map<String, Object> current = sample(id);
        if (!Boolean.TRUE.equals(current.get("cleaned")) && !Boolean.TRUE.equals(current.get("cleanupAllowed"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, (String) current.get("cleanupReason"));
        }
        JsonNode result = gateway.call("DELETE", path(id) + "/details",
                new CleanupRequest(reportId, receipt(id)));
        return json.convertValue(result, new TypeReference<>() {});
    }

    private String path(String id) {
        return "/benchmark-batches/" + UUID.fromString(id);
    }

    private boolean saved(String id) {
        ReportEvidence store = evidence.getIfAvailable();
        return store != null && store.saved(id);
    }

    private String receipt(String id) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("saved-cluster-report/" + id)
                    .getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("无法核验报告凭据", e);
        }
    }

    /** {@inheritDoc} */
    @Override
    public Map<String, Object> sample(String id) {
        return snapshot.execute(status -> readSnapshot(id));
    }

    private Map<String, Object> readSnapshot(String id) {
        Batch batch = mapper.findBatch(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "尚未登记此批次"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("batchId", id);
        result.put("registered", batch.registered());
        result.put("stopped", batch.stoppedAt() != null);
        result.put("cleaned", batch.cleaned());
        if (batch.cleaned()) {
            result.put("counts", Map.of("jobs", 0, "executions", 0, "messages", 0, "attempts", 0));
            result.put("cleanupAllowed", false);
            result.put("cleanupReason", "明细已清理");
            return result;
        }

        Map<String, Long> shards = new LinkedHashMap<>();
        LocalDateTime cutoff = batch.sampledAt().minusSeconds(leaseSeconds);
        for (NodeShards node : mapper.listShards(batch.sampledAt(), cutoff)) {
            shards.put(node.nodeId(), node.shardCount());
        }
        result.put("sampledAt", batch.sampledAt().toInstant(ZoneOffset.UTC).toString());
        result.put("nodes", shards.size());
        result.put("shardsByNode", shards);
        List<Job> jobs = mapper.listJobs(id);
        boolean known = jobs.size() == batch.registered() && jobs.stream().allMatch(j -> j.enabled() != null);
        List<Execution> executions = mapper.listExecutions(id);
        Attempts attempts = mapper.countAttempts(id);
        Messages messages = mapper.countMessages(id);

        result.put("counts", Map.of("jobs", jobs.size(), "executions", executions.size(),
                "messages", messages.total(), "attempts", attempts.total()));
        result.put("sent", messages.sent());
        result.put("scheduled", (long) executions.size());
        long remaining = reconcile(batch, jobs, executions, known, result);
        String blocker;
        if (!known) {
            blocker = "批次计划归属不清";
        } else if (batch.stoppedAt() == null || jobs.stream().anyMatch(Job::enabled)) {
            blocker = "仍有启用计划";
        } else if (remaining > 0 || attempts.active() > 0) {
            blocker = "仍有执行或尝试未结束";
        } else if (!ClusterBatch.occurrencesResolved(result)) {
            blocker = "仍有缺失、重复或计划外执行未核清";
        } else if (messages.total() != executions.stream().mapToLong(Execution::currentAttempt).sum()) {
            blocker = "消息记录不全";
        } else if (messages.pending() > 0) {
            blocker = "仍有待发布消息或无法确认所有投递已消费";
        } else if (!saved(id)) {
            blocker = "尚未核实已保存的报告或报告中仍有未核清的执行";
        } else {
            blocker = null;
        }
        result.put("cleanupAllowed", blocker == null);
        result.put("cleanupReason", blocker);
        return result;
    }

    // 先依上海时区逐次展开 Cron，再用 UTC 的计划触发时间对账，缺失的执行也必须计入积压。
    private long reconcile(Batch batch, List<Job> jobs, List<Execution> executions, boolean known,
                           Map<String, Object> result) {
        LocalDateTime cutoff = batch.stoppedAt() == null ? batch.sampledAt() : batch.stoppedAt();
        CronExpression cron = CronExpression.parse(batch.cronExpression());
        ZonedDateTime fire = batch.firstFireTime().atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of("Asia/Shanghai"));
        Map<LocalDateTime, Set<Long>> due = new LinkedHashMap<>();
        LocalDateTime lastDue = null;
        while (fire != null && !fire.toInstant().isAfter(cutoff.toInstant(ZoneOffset.UTC))) {
            lastDue = LocalDateTime.ofInstant(fire.toInstant(), ZoneOffset.UTC);
            due.put(lastDue, new HashSet<>());
            fire = cron.next(fire);
        }

        long completed = 0, failed = 0, cancelled = 0, remaining = 0;
        LocalDateTime lastFinished = null;
        List<String> duplicates = new ArrayList<>();
        List<String> unexpected = new ArrayList<>();
        for (Execution execution : executions) {
            Set<Long> seen = due.get(execution.scheduledTime());
            if (seen == null) {
                unexpected.add(key(execution.jobId(), execution.scheduledTime()));
            } else if (!seen.add(execution.jobId())) {
                duplicates.add(key(execution.jobId(), execution.scheduledTime()));
            }
            switch (execution.status()) {
                case "SUCCESS" -> {
                    if (seen != null) {
                        completed++;
                    }
                    if (execution.finishedAt() != null && (lastFinished == null || execution.finishedAt().isAfter(lastFinished))) {
                        lastFinished = execution.finishedAt();
                    }
                }
                case "FAILED" -> failed++;
                case "CANCELLED" -> cancelled++;
                default -> remaining++;
            }
        }
        List<String> missing = new ArrayList<>();
        long missingCount = 0;
        for (Map.Entry<LocalDateTime, Set<Long>> slot : due.entrySet()) {
            missingCount += batch.registered() - slot.getValue().size();
            // 限制 SSE 和持久化样例大小，计数始终按完整清单计算。
            if (slot.getValue().size() < jobs.size() && missing.size() < 1000) {
                for (Job job : jobs) {
                    if (!slot.getValue().contains(job.jobId())) {
                        missing.add(key(job.jobId(), slot.getKey()));
                    }
                    if (missing.size() == 1000) {
                        break;
                    }
                }
            }
        }
        long total = (long) due.size() * batch.registered();
        boolean ok = known && total == completed && missingCount == 0 && duplicates.isEmpty()
                && unexpected.isEmpty() && remaining == 0 && failed == 0 && cancelled == 0;
        LocalDateTime end = batch.stoppedAt() == null || remaining > 0 ? batch.sampledAt() : cutoff;
        if (lastFinished != null && lastFinished.isAfter(end)) {
            end = lastFinished;
        }
        result.put("due", total);
        result.put("backlog", total - completed);
        result.put("completed", completed);
        result.put("failed", failed);
        result.put("cancelled", cancelled);
        result.put("remaining", remaining);
        result.put("missing", missing);
        result.put("missingCount", missingCount);
        result.put("duplicates", duplicates);
        result.put("unexpected", unexpected);
        result.put("ok", ok);
        result.put("completedPerSecond", completed * 1000.0 / Math.max(1, Duration.between(batch.startedAt(), end).toMillis()));
        result.put("startP99", null);
        result.put("drainMs", ok && lastDue != null && lastFinished != null
                ? Duration.between(lastDue, lastFinished).toMillis() : null);
        return remaining;
    }

    private String key(long job, LocalDateTime time) {
        return job + "@" + time.toInstant(ZoneOffset.UTC);
    }

    /** 发送给调度实例的批次编号、计划数和六段 Cron。 */
    private record BatchRegistration(String runId, int count, String cronExpression) {
    }

    /** 已保存的报告编号及其校验凭据，仅发送给内部清理接口。 */
    private record CleanupRequest(String reportId, String receipt) {
    }
}
