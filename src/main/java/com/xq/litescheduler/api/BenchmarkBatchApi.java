package com.xq.litescheduler.api;

import com.xq.litescheduler.job.ScheduleTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;

/** 内部批次写入口。与定时计划、执行记录和待发消息共用数据库事务。 */
@RestController
@RequestMapping("/benchmark-batches")
@ConditionalOnProperty(name = "litescheduler.console.enabled", havingValue = "true")
@Transactional
public class BenchmarkBatchApi {
    private final JdbcClient jdbc;
    private final ScheduleTime clock;
    private final String token;

    public BenchmarkBatchApi(JdbcClient jdbc, ScheduleTime clock, @Value("${console.token:}") String token) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.token = token;
    }

    @PostMapping
    public Map<String, Object> register(@RequestHeader(value = "X-Admin-Token", required = false) String provided,
                                        @RequestBody JsonNode body) {
        AdminAccess.require(token, provided);
        String id = body.path("runId").asString("");
        checkId(id);
        JsonNode size = body.path("count");
        String cron = body.path("cronExpression").asString("").strip();
        if (body.size() != 3 || !size.isIntegralNumber() || !size.canConvertToInt()
                || size.intValue() < 1 || size.intValue() > 500 || cron.length() > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供运行编号、1 至 500 个任务和六段 Cron");
        }
        LocalDateTime first;
        try {
            first = clock.Next(cron);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cron 格式错误或没有未来触发点");
        }
        jdbc.sql("CALL register_benchmark(?,?,?,?)").params(id, size.intValue(), cron, first).update();
        Batch batch = lockBatch(id);
        if (!batch.cronExpression().equals(cron) || batch.registered() != size.intValue()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该运行编号已登记其他参数");
        }
        var jobs = jdbc.sql("SELECT job_id FROM benchmark_job WHERE batch_id = ? ORDER BY job_id")
                .param(id).query(String.class).list();
        return Map.of("batchId", id, "registered", batch.registered(), "jobIds", jobs,
                "cronExpression", cron, "firstFireTime", batch.firstFireTime().toInstant(ZoneOffset.UTC),
                "stopped", batch.stoppedAt() != null, "cleaned", batch.cleanedAt() != null);
    }

    @PostMapping("/{id}/stop")
    public Map<String, Object> stop(@RequestHeader(value = "X-Admin-Token", required = false) String provided,
                                    @PathVariable String id) {
        AdminAccess.require(token, provided);
        checkId(id);
        Batch batch = lockBatch(id);
        if (batch.stoppedAt() == null) {
            // 与计划推进争用同一行锁，取得全部锁后再记录截止时间。
            int paused = jdbc.sql("""
                    UPDATE benchmark_job b JOIN scheduler_job j ON j.job_id = b.job_id
                    SET j.enabled = FALSE, j.version = j.version + 1
                    WHERE b.batch_id = ? AND j.enabled = TRUE
                    """).param(id).update();
            if (paused != batch.registered()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "压测计划归属或状态异常");
            }
            jdbc.sql("UPDATE benchmark_batch SET stopped_at = UTC_TIMESTAMP(6) WHERE batch_id = ?")
                    .param(id).update();
            batch = lockBatch(id);
        }
        long remaining = jdbc.sql("""
                SELECT COUNT(*) FROM benchmark_job b JOIN job_execution e ON e.job_id = b.job_id
                WHERE b.batch_id = ? AND e.status NOT IN ('SUCCESS','FAILED','CANCELLED')
                """).param(id).query(Long.class).single();
        return Map.of("batchId", id, "paused", batch.registered(), "remaining", remaining,
                "stopped", true, "stoppedAt", batch.stoppedAt().toInstant(ZoneOffset.UTC),
                "cleaned", batch.cleanedAt() != null);
    }

    private void checkId(String id) {
        try {
            if (UUID.fromString(id).toString().equals(id)) return;
        } catch (IllegalArgumentException ignored) {
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "运行编号必须为 UUID");
    }

    private Batch lockBatch(String id) {
        return jdbc.sql("""
                SELECT registered, cron_expression, first_fire_time, stopped_at, cleaned_at
                FROM benchmark_batch WHERE batch_id = ? FOR UPDATE
                """).param(id).query(Batch.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "压测批次不存在"));
    }

    private record Batch(int registered, String cronExpression, LocalDateTime firstFireTime,
                         LocalDateTime stoppedAt, LocalDateTime cleanedAt) {}
}
