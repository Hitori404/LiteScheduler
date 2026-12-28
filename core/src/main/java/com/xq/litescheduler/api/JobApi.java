package com.xq.litescheduler.api;

import com.xq.litescheduler.job.ScheduleTime;
import com.xq.litescheduler.scheduler.JobClaimTransaction;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 管理定时计划。写请求在一个事务中完成校验、更新和结果读取。 */
@RestController
@RequestMapping("/jobs")
public class JobApi {

    private static final String selectJob = """
            SELECT job_id, job_name, cron_expression, enabled, next_fire_time, version,
                   resource_id, program_arguments, timeout_seconds, max_attempts FROM scheduler_job
            """;
    private final JdbcClient jdbcClient;
    private final ScheduleTime scheduleTime;
    private final JobClaimTransaction executions;
    @Value("${litescheduler.console.enabled:false}")
    private boolean consoleEnabled;
    @Value("${console.token:}")
    private String token;

    /** 使用数据库客户端保存计划，使用统一时钟计算下次触发点。 */
    public JobApi(JdbcClient jdbcClient, ScheduleTime scheduleTime, JobClaimTransaction executions) {
        this.jdbcClient = jdbcClient;
        this.scheduleTime = scheduleTime;
        this.executions = executions;
    }

    /** 根据请求中的名称和 Cron 创建启用的计划，返回已分片的初始版本。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public JobView Create(@RequestBody JsonNode request,
                          @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        var settings = RunSettings.from(request, RunSettings.SIMULATED);
        checkProgram(settings, supplied);
        String name = Text(request, "jobName");
        String cron = Text(request, "cronExpression");
        LocalDateTime nextFireTime = NextTime(cron);
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO scheduler_job (job_name, cron_expression, next_fire_time, shard_id,
                                           resource_id, program_arguments, timeout_seconds, max_attempts)
                VALUES (?, ?, ?, -1, ?, ?, ?, ?)
                """).params(name, cron, nextFireTime, settings.resourceId(), settings.arguments(),
                settings.timeoutSeconds(), settings.maxAttempts()).update(keys);
        Number key = keys.getKey();
        if (key == null) {
            throw new IllegalStateException("MySQL 未返回计划编号");
        }
        long jobId = key.longValue();
        int updated = jdbcClient.sql("""
                UPDATE scheduler_job j JOIN scheduler_shard s ON s.shard_id = MOD(CRC32(CAST(j.job_id AS CHAR)), 16)
                SET j.shard_id = s.shard_id WHERE j.job_id = ? AND j.shard_id = -1
                """).param(jobId).update();
        if (updated != 1) {
            throw new IllegalStateException("计划分片缺失，创建回滚");
        }
        return Get(jobId);
    }

    /** 按正整数任务编号查询计划，找不到时返回 404。 */
    @GetMapping("/{jobId}")
    public JobView Get(@PathVariable long jobId) {
        if (jobId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务编号必须为正数");
        }
        Optional<JobView> job = jdbcClient.sql(selectJob + " WHERE job_id = ?")
                .param(jobId).query(JobView.class).optional();
        if (job.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "计划不存在");
        }
        return job.get();
    }

    /** 按任务编号递增返回一页，首页不传游标。 */
    @GetMapping
    public List<JobView> ListJobs(@RequestParam(defaultValue = "20") int limit,
                                  @RequestParam(required = false) Long afterJobId) {
        CheckPage(limit, afterJobId);
        long cursor = afterJobId == null ? 0 : afterJobId;
        return jdbcClient.sql(selectJob + " WHERE job_id > ? ORDER BY job_id LIMIT ?")
                .params(cursor, limit).query(JobView.class).list();
    }

    /** 检查两类列表的页长和上页末尾编号。 */
    static void CheckPage(int limit, Long cursor) {
        if (limit < 1 || limit > 100 || cursor != null && cursor <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "limit 取 1 到 100，游标必须为正数");
        }
    }

    /** 按路径编号和请求版本修改名称及 Cron，保留启停状态。 */
    @PutMapping("/{jobId}")
    @Transactional
    public JobView Update(@PathVariable long jobId, @RequestBody JsonNode request,
                          @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        String name = Text(request, "jobName");
        String cron = Text(request, "cronExpression");
        JobView job = Current(jobId, request, supplied);
        var settings = RunSettings.from(request, job.settings());
        checkProgram(settings, supplied);
        boolean reschedule = !cron.equals(job.cronExpression());
        if (reschedule || settings.resourceId() != null) RequireOrdinary(jobId);
        LocalDateTime next = reschedule ? NextTime(cron) : job.nextFireTime();
        return Save(job, name, cron, next, job.enabled(), settings);
    }

    /** 暂停指定版本的启用计划，保留原计划时间，返回新版本。 */
    @PostMapping("/{jobId}/pause")
    @Transactional
    public JobView Pause(@PathVariable long jobId, @RequestBody JsonNode request,
                         @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        JobView job = Current(jobId, request, supplied);
        RequireOrdinary(jobId);
        if (!job.enabled()) {
            throw Conflict();
        }
        return Save(job, job.jobName(), job.cronExpression(), job.nextFireTime(), false, job.settings());
    }

    /** 恢复指定版本的停用计划，从数据库当前时间重新计算下一次触发点。 */
    @PostMapping("/{jobId}/resume")
    @Transactional
    public JobView Resume(@PathVariable long jobId, @RequestBody JsonNode request,
                          @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        JobView job = Current(jobId, request, supplied);
        checkProgram(job.settings(), supplied);
        RequireOrdinary(jobId);
        if (job.enabled()) {
            throw Conflict();
        }
        return Save(job, job.jobName(), job.cronExpression(), NextTime(job.cronExpression()), true, job.settings());
    }

    private void checkProgram(RunSettings settings, String supplied) {
        if (settings.resourceId() == null) return;
        AdminAccess.require(token, supplied);
        if (!consoleEnabled || jdbcClient.sql("""
                SELECT resource_id FROM program_resource WHERE resource_id = ? AND status = 'READY' FOR SHARE
                """).param(Long.parseLong(settings.resourceId())).query(Long.class).optional().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择已核验的可用脚本");
        }
    }

    public record Accepted(String executionId) {}

    @PostMapping("/{jobId}/run-now")
    @Transactional
    public Accepted runNow(@PathVariable long jobId, @RequestBody JsonNode request,
                           @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        AdminAccess.require(token, supplied);
        String id = request.path("requestId").asString("");
        try {
            if (id.length() != 36 || !UUID.fromString(id).toString().equalsIgnoreCase(id)) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供 UUID 格式的 requestId");
        }
        if (jobId <= 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "任务编号必须为正数");
        record Revision(long version, long lastEditVersion) {}
        var revision = jdbcClient.sql("SELECT version, last_edit_version FROM scheduler_job WHERE job_id = ? FOR UPDATE")
                .param(jobId).query(Revision.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "计划不存在"));
        RequireOrdinary(jobId);
        String requestId = UUID.fromString(id).toString();
        // 确认框打开后计划可能已经变更。旧请求先返回原执行，新请求才校验所见版本。
        var previous = jdbcClient.sql("""
                SELECT execution_id FROM job_execution WHERE job_id = ? AND manual_request_id = ? FOR UPDATE
                """).params(jobId, requestId).query(String.class).optional();
        if (previous.isPresent()) return new Accepted(previous.get());
        if (request.has("version")) {
            // 同秒定时推进只改下一次时间，不应使已经确认的手动执行失效。
            long seen = requiredVersion(request);
            if (seen < revision.lastEditVersion() || seen > revision.version()) throw Conflict();
        }
        return new Accepted(Long.toString(executions.runNow(jobId, requestId)));
    }

    private void RequireOrdinary(long jobId) {
        if (consoleEnabled && jdbcClient.sql("SELECT 1 FROM benchmark_job WHERE job_id = ?")
                .param(jobId).query(Integer.class).optional().isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "压测计划仅可改名，启停和触发规则由批次统一管理");
        }
    }

    /** 核对请求中明确提供的非负整数版本并返回对应编号的当前计划。 */
    private JobView Current(long jobId, JsonNode request, String supplied) {
        long version = requiredVersion(request);
        JobView job = Get(jobId);
        if (job.resourceId() != null) AdminAccess.require(token, supplied);
        if (version != job.version()) {
            throw Conflict();
        }
        return job;
    }

    private long requiredVersion(JsonNode request) {
        JsonNode version = request.path("version");
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供非负整数 version");
        }
        return version.longValue();
    }

    /** 按旧计划的版本和启停状态保存新名称、规则、触发时间和开关，返回更新后的计划。 */
    private JobView Save(JobView job, String name, String cron, LocalDateTime next, boolean enabled, RunSettings settings) {
        int updated = jdbcClient.sql("""
                UPDATE scheduler_job SET job_name = ?, cron_expression = ?, next_fire_time = ?,
                        enabled = ?, last_edit_version = version + 1, version = version + 1, resource_id = ?,
                        program_arguments = ?, timeout_seconds = ?, max_attempts = ?
                WHERE job_id = ? AND version = ? AND enabled = ?
                """).params(name, cron, next, enabled, settings.resourceId(), settings.arguments(),
                settings.timeoutSeconds(), settings.maxAttempts(), job.jobId(), job.version(), job.enabled()).update();
        if (updated != 1) {
            throw Conflict();
        }
        return Get(job.jobId());
    }

    /** 返回需要调用方重新查询的冲突响应。 */
    private ResponseStatusException Conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "计划版本或状态冲突，请重新查询");
    }

    /** 从请求取指定文本字段，拒绝空白、非文本和超过 128 个字符的值。 */
    private String Text(JsonNode request, String field) {
        JsonNode value = request.path(field);
        if (!value.isString() || value.asString().isBlank()
                || value.asString().codePointCount(0, value.asString().length()) > 128) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " 必须为 1 到 128 个字符");
        }
        return value.asString().strip();
    }

    /** 返回给定 Cron 的下一次 UTC 时间，无法触发时报告参数错误。 */
    private LocalDateTime NextTime(String cron) {
        try {
            return scheduleTime.Next(cron);
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Cron 格式错误或没有未来触发点");
        }
    }
}
