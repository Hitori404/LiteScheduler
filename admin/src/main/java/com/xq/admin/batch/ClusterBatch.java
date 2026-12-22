package com.xq.admin.batch;

import com.xq.admin.SchedulerGateway;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.*;

/** 写操作只经就绪实例。每次对账在同一只读快照里核对到期清单与实际执行。 */
@Component
public class ClusterBatch {
    private final SchedulerGateway gateway;
    private final JdbcClient jdbc;
    private final TransactionTemplate snapshot;
    private final ObjectProvider<ReportEvidence> evidence;
    private final ObjectMapper json;
    private final String token;
    private final int leaseSeconds;

    public ClusterBatch(SchedulerGateway gateway, JdbcClient jdbc, PlatformTransactionManager transactions,
                        ObjectProvider<ReportEvidence> evidence, ObjectMapper json, @Value("${console.token:}") String token,
                        @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds) {
        this.gateway = gateway;
        this.jdbc = jdbc;
        this.snapshot = new TransactionTemplate(transactions);
        this.snapshot.setReadOnly(true);
        this.evidence = evidence;
        this.json = json;
        this.token = token;
        this.leaseSeconds = leaseSeconds;
    }

    public Map<String, Object> start(String id, int count, String cronExpression) {
        gateway.call("POST", "/benchmark-batches", Map.of("runId", id, "count", count, "cronExpression", cronExpression));
        return sample(id);
    }

    public Map<String, Object> stop(String id) {
        gateway.call("POST", path(id) + "/stop", null);
        return sample(id);
    }

    public Map<String, Object> clean(String id, String reportId) {
        if (!id.equals(reportId) || !saved(id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "未核实本批次的持久化报告");
        }
        var current = sample(id);
        if (!Boolean.TRUE.equals(current.get("cleaned")) && !Boolean.TRUE.equals(current.get("cleanupAllowed"))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, (String) current.get("cleanupReason"));
        }
        var result = gateway.call("DELETE", path(id) + "/details",
                Map.of("reportId", reportId, "receipt", receipt(id)));
        return json.convertValue(result, new tools.jackson.core.type.TypeReference<>() {});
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

    public Map<String, Object> sample(String id) {
        return snapshot.execute(status -> readSnapshot(id));
    }

    private Map<String, Object> readSnapshot(String id) {
        var batch = jdbc.sql("""
                SELECT registered, cron_expression, first_fire_time, started_at, stopped_at,
                       cleaned_at IS NOT NULL AS cleaned, UTC_TIMESTAMP(6) AS sampled_at
                FROM benchmark_batch WHERE batch_id = ?
                """).param(id).query(Batch.class).optional()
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
        jdbc.sql("""
                SELECT n.node_id, COUNT(s.shard_id)
                FROM scheduler_node n LEFT JOIN scheduler_shard s
                  ON s.owner_id = n.node_id AND s.lease_until > ? AND s.handing_over = FALSE
                WHERE n.heartbeat_at > ? GROUP BY n.node_id ORDER BY n.node_id
                """).params(batch.sampledAt(), batch.sampledAt().minusSeconds(leaseSeconds))
                .query((rs, row) -> Map.entry(rs.getString(1), rs.getLong(2)))
                .list().forEach(entry -> shards.put(entry.getKey(), entry.getValue()));
        result.put("sampledAt", batch.sampledAt().toInstant(ZoneOffset.UTC).toString());
        result.put("nodes", shards.size());
        result.put("shardsByNode", shards);
        var jobs = jdbc.sql("""
                SELECT b.job_id, j.enabled FROM benchmark_job b LEFT JOIN scheduler_job j USING(job_id)
                WHERE b.batch_id = ? ORDER BY b.job_id
                """).param(id).query(Job.class).list();
        boolean known = jobs.size() == batch.registered() && jobs.stream().allMatch(j -> j.enabled() != null);
        var executions = jdbc.sql("""
                SELECT e.job_id, e.scheduled_time, e.status, e.current_attempt, a.finished_at
                FROM benchmark_job b JOIN job_execution e USING(job_id)
                LEFT JOIN job_attempt a ON a.execution_id = e.execution_id AND a.attempt_no = e.current_attempt
                WHERE b.batch_id = ?
                """).param(id).query(Execution.class).list();
        var attempts = jdbc.sql("""
                SELECT COUNT(*) AS total, COUNT(*) - COUNT(a.finished_at) AS active
                FROM benchmark_job b JOIN job_execution e USING(job_id) JOIN job_attempt a USING(execution_id)
                WHERE b.batch_id = ?
                """).param(id).query(Attempts.class).single();
        var messages = jdbc.sql("""
                SELECT COUNT(*) AS total,
                       COUNT(CASE WHEN o.status = 'SENT' AND o.attempt_no = 1 THEN 1 END) AS sent,
                       COUNT(CASE WHEN o.status <> 'SENT'
                         OR NOT EXISTS (SELECT 1 FROM benchmark_delivery d WHERE d.message_id = o.message_id)
                         OR EXISTS (SELECT 1 FROM benchmark_delivery d WHERE d.message_id = o.message_id AND d.acked_at IS NULL)
                       THEN 1 END) AS pending
                FROM benchmark_job b JOIN job_execution e USING(job_id) JOIN job_outbox o USING(execution_id)
                WHERE b.batch_id = ?
                """).param(id).query(Messages.class).single();

        result.put("counts", Map.of("jobs", jobs.size(), "executions", executions.size(),
                "messages", messages.total(), "attempts", attempts.total()));
        result.put("sent", messages.sent());
        result.put("scheduled", (long) executions.size());
        long remaining = reconcile(batch, jobs, executions, known, result);
        String blocker = null;
        if (!known) blocker = "批次计划归属不清";
        else if (batch.stoppedAt() == null || jobs.stream().anyMatch(Job::enabled)) blocker = "仍有启用计划";
        else if (remaining > 0 || attempts.active() > 0) blocker = "仍有执行或尝试未结束";
        else if (!occurrencesResolved(result)) blocker = "仍有缺失、重复或计划外执行未核清";
        else if (messages.total() != executions.stream().mapToLong(Execution::currentAttempt).sum()) blocker = "消息记录不全";
        else if (messages.pending() > 0) blocker = "仍有待发布消息或无法确认所有投递已消费";
        else if (!saved(id)) blocker = "尚未核实已保存的报告或报告中仍有未核清的执行";
        result.put("cleanupAllowed", blocker == null);
        result.put("cleanupReason", blocker);
        return result;
    }

    public static boolean occurrencesResolved(Map<String, Object> report) {
        return report.get("missingCount") instanceof Number count && count.longValue() == 0
                && List.of().equals(report.get("missing"))
                && List.of().equals(report.get("duplicates"))
                && List.of().equals(report.get("unexpected"));
    }

    private long reconcile(Batch batch, List<Job> jobs, List<Execution> executions, boolean known,
                           Map<String, Object> result) {
        var cutoff = batch.stoppedAt() == null ? batch.sampledAt() : batch.stoppedAt();
        var cron = CronExpression.parse(batch.cronExpression());
        var fire = batch.firstFireTime().atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of("Asia/Shanghai"));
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
        for (var execution : executions) {
            var seen = due.get(execution.scheduledTime());
            if (seen == null) unexpected.add(key(execution.jobId(), execution.scheduledTime()));
            else if (!seen.add(execution.jobId())) duplicates.add(key(execution.jobId(), execution.scheduledTime()));
            switch (execution.status()) {
                case "SUCCESS" -> {
                    if (seen != null) completed++;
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
        for (var slot : due.entrySet()) {
            missingCount += batch.registered() - slot.getValue().size();
            // 限制 SSE 和持久化样例大小，计数始终按完整清单计算。
            if (slot.getValue().size() < jobs.size() && missing.size() < 1000) {
                for (var job : jobs) {
                    if (!slot.getValue().contains(job.jobId())) missing.add(key(job.jobId(), slot.getKey()));
                    if (missing.size() == 1000) break;
                }
            }
        }
        long total = (long) due.size() * batch.registered();
        boolean ok = known && total == completed && missingCount == 0 && duplicates.isEmpty()
                && unexpected.isEmpty() && remaining == 0 && failed == 0 && cancelled == 0;
        LocalDateTime end = batch.stoppedAt() == null || remaining > 0 ? batch.sampledAt() : cutoff;
        if (lastFinished != null && lastFinished.isAfter(end)) end = lastFinished;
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

    private record Batch(int registered, String cronExpression, LocalDateTime firstFireTime, LocalDateTime startedAt,
                         LocalDateTime stoppedAt, boolean cleaned, LocalDateTime sampledAt) {}
    private record Job(long jobId, Boolean enabled) {}
    private record Execution(long jobId, LocalDateTime scheduledTime, String status,
                             int currentAttempt, LocalDateTime finishedAt) {}
    private record Attempts(long total, long active) {}
    private record Messages(long total, long sent, long pending) {}
}
