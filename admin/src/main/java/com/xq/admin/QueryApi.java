package com.xq.admin;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
@Transactional(readOnly = true)
class QueryApi {
    private final JdbcClient jdbc;

    QueryApi(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    private static final String SECONDS = "yyyy-MM-dd'T'HH:mm:ss'Z'";
    private static final String MICROS = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'";
    private static final String JOBS = """
             FROM scheduler_job j LEFT JOIN benchmark_job b ON b.job_id = j.job_id
             WHERE (:included OR b.batch_id IS NULL) AND (:batch IS NULL OR b.batch_id = :batch)
               AND (:job IS NULL OR j.job_id = :job) AND (:enabled IS NULL OR j.enabled = :enabled)
               AND (:keyword IS NULL OR LOCATE(:keyword, j.job_name) > 0)
            """;

    record Job(long jobId, String jobName, String cronExpression, boolean enabled,
               @JsonFormat(pattern = SECONDS) LocalDateTime nextFireTime, long version, int shardId, String batchId) {}

    record Page<T>(List<T> items, long total, int page, int size) {}

    @GetMapping("/jobs")
    Page<Job> jobs(@RequestParam(required = false) Long jobId,
                   @RequestParam(required = false) String keyword,
                   @RequestParam(required = false) Boolean enabled,
                   @RequestParam(defaultValue = "false") boolean includeBenchmarks,
                   @RequestParam(required = false) String batchId,
                   @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        var params = filters(includeBenchmarks, batchId);
        params.put("job", positive(jobId));
        params.put("keyword", keyword);
        params.put("enabled", enabled);
        return page("SELECT j.*, b.batch_id ", JOBS, " ORDER BY j.job_id", params, page, size, Job.class);
    }

    record HistoryEntry(long executionId, long jobId, String jobName,
                        @JsonFormat(pattern = SECONDS) LocalDateTime scheduledTime,
                        String status, int currentAttempt,
                        @JsonFormat(pattern = MICROS) LocalDateTime nextRetryTime) {}

    // 单计划历史沿用调度实例的编号游标，切换来源时不换成按时间排序的页码。
    @GetMapping("/jobs/{jobId}/executions")
    List<HistoryEntry> history(@PathVariable long jobId, @RequestParam(defaultValue = "20") int limit,
                               @RequestParam(required = false) Long beforeExecutionId) {
        if (limit < 1 || limit > 100) {
            throw new ResponseStatusException(BAD_REQUEST, "每页 1 至 100 条记录");
        }
        positive(beforeExecutionId);
        if (!jdbc.sql("SELECT EXISTS(SELECT 1 FROM scheduler_job WHERE job_id = ?)")
                .param(positive(jobId)).query(Boolean.class).single()) {
            throw new ResponseStatusException(NOT_FOUND, "计划不存在");
        }
        return jdbc.sql("""
                SELECT execution_id, job_id, job_name, scheduled_time, status, current_attempt, next_retry_time
                FROM job_execution
                WHERE job_id = :job AND (:before IS NULL OR execution_id < :before)
                ORDER BY execution_id DESC LIMIT :limit
                """).param("job", jobId).param("before", beforeExecutionId).param("limit", limit)
                .query(HistoryEntry.class).list();
    }

    private static final String EXECUTION_FIELDS = """
            SELECT e.execution_id, e.job_id, e.job_name, e.scheduled_time, e.status,
                   e.current_attempt, e.next_retry_time, b.batch_id,
                   (SELECT a.error_message FROM job_attempt a
                     WHERE a.execution_id = e.execution_id AND a.result = 'FAILED'
                     ORDER BY a.attempt_no DESC LIMIT 1) AS last_error
            """;
    private static final String EXECUTIONS = """
             FROM job_execution e LEFT JOIN benchmark_job b ON b.job_id = e.job_id
             WHERE (:included OR b.batch_id IS NULL) AND (:batch IS NULL OR b.batch_id = :batch)
               AND (:start IS NULL OR e.scheduled_time >= :start)
               AND (:end IS NULL OR e.scheduled_time < :end)
            """;
    private static final String EXECUTION_FILTER = EXECUTIONS + """
               AND (:job IS NULL OR e.job_id = :job) AND (:execution IS NULL OR e.execution_id = :execution)
               AND (:anyStatus OR e.status IN (:statuses))
               AND (:executor IS NULL OR EXISTS (
                   SELECT 1 FROM job_attempt a WHERE a.execution_id = e.execution_id AND a.executor_id = :executor))
            """;
    private static final String RECENT = " ORDER BY e.scheduled_time DESC, e.execution_id DESC";

    record Execution(long executionId, long jobId, String jobName,
                     @JsonFormat(pattern = SECONDS) LocalDateTime scheduledTime,
                     String status, int currentAttempt,
                     @JsonFormat(pattern = MICROS) LocalDateTime nextRetryTime,
                     String batchId, String lastError) {}

    @GetMapping("/executions")
    Page<Execution> executions(@RequestParam(required = false) Long jobId,
                               @RequestParam(required = false) Long executionId,
                               @RequestParam(required = false) List<String> status,
                               @RequestParam(required = false) String executorId,
                               @RequestParam(required = false) Instant from,
                               @RequestParam(required = false) Instant to,
                               @RequestParam(defaultValue = "false") boolean includeBenchmarks,
                               @RequestParam(required = false) String batchId,
                               @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        var params = filters(includeBenchmarks, batchId);
        window(params, from, to, status);
        params.put("job", positive(jobId));
        params.put("execution", positive(executionId));
        params.put("executor", executorId);
        return page(EXECUTION_FIELDS, EXECUTION_FILTER, RECENT, params, page, size, Execution.class);
    }

    record Attempt(int attemptNo, @JsonFormat(pattern = MICROS) LocalDateTime claimedAt,
                   @JsonFormat(pattern = MICROS) LocalDateTime finishedAt,
                   String result, String errorMessage, String executorId, Long messageId) {}

    record Detail(@JsonUnwrapped Execution execution, List<Attempt> attempts, String source) {}

    @GetMapping("/executions/{id}")
    Detail detail(@PathVariable long id) {
        var execution = jdbc.sql(EXECUTION_FIELDS + """
                FROM job_execution e LEFT JOIN benchmark_job b ON b.job_id = e.job_id
                WHERE e.execution_id = ?
                """).param(positive(id)).query(Execution.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "执行不存在或明细已清理"));
        var attempts = jdbc.sql("""
                SELECT a.attempt_no, a.claimed_at, a.finished_at, a.result, a.error_message, a.executor_id,
                       o.message_id
                FROM job_attempt a LEFT JOIN job_outbox o ON o.execution_id = a.execution_id AND o.attempt_no = a.attempt_no
                WHERE a.execution_id = ? ORDER BY a.attempt_no
                """).param(id).query(Attempt.class).list();
        return new Detail(execution, attempts, "database");
    }

    private static final String MESSAGES = """
             FROM job_outbox o LEFT JOIN job_execution e ON e.execution_id = o.execution_id
             LEFT JOIN benchmark_job b ON b.job_id = e.job_id
             WHERE (:included OR b.batch_id IS NULL) AND (:batch IS NULL OR b.batch_id = :batch)
               AND (:message IS NULL OR o.message_id = :message)
               AND (:execution IS NULL OR o.execution_id = :execution)
               AND (:attempt IS NULL OR o.attempt_no = :attempt)
               AND (:anyStatus OR o.status IN (:statuses))
               AND (:start IS NULL OR o.created_at >= :start)
               AND (:end IS NULL OR o.created_at < :end)
            """;

    record Message(long messageId, long executionId, int attemptNo, String status, long failureCount,
                   String lastError, @JsonFormat(pattern = MICROS) LocalDateTime createdAt,
                   @JsonFormat(pattern = MICROS) LocalDateTime nextSendAt,
                   @JsonFormat(pattern = MICROS) LocalDateTime sentAt, String batchId) {}

    @GetMapping("/messages")
    Page<Message> messages(@RequestParam(required = false) Long messageId,
                           @RequestParam(required = false) Long executionId,
                           @RequestParam(required = false) Long attemptNo,
                           @RequestParam(required = false) List<String> status,
                           @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                           @RequestParam(defaultValue = "true") boolean includeBenchmarks,
                           @RequestParam(required = false) String batchId,
                           @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
        var params = filters(includeBenchmarks, batchId);
        window(params, from, to, status);
        params.put("message", positive(messageId));
        params.put("execution", positive(executionId));
        params.put("attempt", positive(attemptNo));
        return page("""
                SELECT o.message_id, o.execution_id, o.attempt_no, o.status, o.failure_count, o.last_error,
                       o.created_at, o.next_send_at, o.sent_at, b.batch_id
                """, MESSAGES, " ORDER BY o.message_id DESC", params, page, size, Message.class);
    }

    private void window(Map<String, Object> params, Instant from, Instant to, List<String> statuses) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new ResponseStatusException(BAD_REQUEST, "结束时间必须晚于开始时间");
        }
        params.put("start", from == null ? null : LocalDateTime.ofInstant(from, ZoneOffset.UTC));
        params.put("end", to == null ? null : LocalDateTime.ofInstant(to, ZoneOffset.UTC));
        boolean any = statuses == null || statuses.isEmpty();
        params.put("anyStatus", any);
        params.put("statuses", any ? List.of("") : statuses);
    }

    record Bucket(Instant from, Instant to, Map<String, Long> statusCounts) {}

    record Overview(Instant sampledAt, Instant from, Instant to, long jobCount, long retryWaiting,
                    Map<String, Long> statusCounts, List<Bucket> buckets, List<Execution> recentExecutions) {}

    private Map<String, Long> zeroCounts() {
        return new LinkedHashMap<>(Map.of("SUCCESS", 0L, "WAITING", 0L, "RUNNING", 0L, "RETRY_WAIT", 0L,
                "CANCELLED", 0L, "FAILED", 0L));
    }

    @GetMapping("/overview")
    Overview overview(@RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                      @RequestParam(defaultValue = "hour") String bucket,
                      @RequestParam(defaultValue = "false") boolean includeBenchmarks) {
        int seconds = switch (bucket) {
            case "hour" -> 3600;
            case "minute" -> 60;
            default -> throw new ResponseStatusException(BAD_REQUEST, "仅支持按小时或分钟汇总");
        };
        Instant sample = Instant.now();
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        if (from == null) {
            from = sample.atZone(shanghai).toLocalDate().atStartOfDay(shanghai).toInstant();
        }
        if (to == null) {
            to = from.plus(Duration.ofDays(1));
        }
        if (Duration.between(from, to).compareTo(Duration.ofSeconds(seconds * 10080L)) > 0) {
            throw new ResponseStatusException(BAD_REQUEST, "时间范围过大，请缩短范围或按小时汇总");
        }
        var params = filters(includeBenchmarks, null);
        window(params, from, to, null);
        params.put("width", seconds);
        List<Bucket> buckets = new ArrayList<>();
        for (Instant start = from; start.isBefore(to); start = start.plusSeconds(seconds)) {
            Instant end = start.plusSeconds(seconds);
            buckets.add(new Bucket(start, end.isAfter(to) ? to : end, zeroCounts()));
        }
        Map<String, Long> totals = zeroCounts();
        jdbc.sql("""
                SELECT FLOOR(TIMESTAMPDIFF(SECOND, CAST(:start AS DATETIME(6)), e.scheduled_time) / :width) AS slot,
                       e.status, COUNT(*) AS amount
                """ + EXECUTIONS + " GROUP BY slot, e.status").params(params).query((rs, row) -> {
            String status = rs.getString("status");
            long amount = rs.getLong("amount");
            totals.merge(status, amount, Long::sum);
            buckets.get(rs.getInt("slot")).statusCounts().put(status, amount);
            return status;
        }).list();
        long jobs = jdbc.sql("""
                SELECT COUNT(*) FROM scheduler_job j LEFT JOIN benchmark_job b ON b.job_id = j.job_id
                WHERE :included OR b.batch_id IS NULL
                """).params(params).query(Long.class).single();
        long waiting = jdbc.sql("""
                SELECT COUNT(*) FROM job_execution e LEFT JOIN benchmark_job b ON b.job_id = e.job_id
                WHERE e.status = 'RETRY_WAIT' AND (:included OR b.batch_id IS NULL)
                """).params(params).query(Long.class).single();
        var recent = jdbc.sql(EXECUTION_FIELDS + EXECUTIONS + RECENT + " LIMIT 10")
                .params(params).query(Execution.class).list();
        return new Overview(sample, from, to, jobs, waiting, totals, buckets, recent);
    }

    private Map<String, Object> filters(boolean include, String batch) {
        Map<String, Object> params = new HashMap<>();
        params.put("included", include || batch != null);
        params.put("batch", batch);
        return params;
    }

    private Long positive(Long value) {
        if (value != null && value <= 0) {
            throw new ResponseStatusException(BAD_REQUEST, "编号必须为正数");
        }
        return value;
    }

    private <T> Page<T> page(String select, String filter, String order, Map<String, Object> params,
                             int page, int size, Class<T> itemType) {
        if (page < 1 || size < 1 || size > 100) {
            throw new ResponseStatusException(BAD_REQUEST, "页码从 1 开始，每页 1 至 100 条记录");
        }
        long total = jdbc.sql("SELECT COUNT(*) " + filter).params(params).query(Long.class).single();
        var items = jdbc.sql(select + filter + order + " LIMIT :size OFFSET :offset")
                .params(params).param("size", size).param("offset", (page - 1L) * size)
                .query(itemType).list();
        return new Page<>(items, total, page, size);
    }
}
