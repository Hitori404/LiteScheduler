package com.xq.litescheduler;

import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardAllocator;
import com.xq.litescheduler.scheduler.MySqlJobScheduler;
import com.xq.litescheduler.scheduler.ScheduledJob;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 通过 HTTP 接口验证独立 MySQL 库中的计划生命周期和执行历史，并发用例在独立连接提交并清理，其余用例回滚。 */
@SpringBootTest(properties = {"litescheduler.dispatch.enabled=false", "litescheduler.background.enabled=false",
        "litescheduler.console.enabled=true", "console.token=management-test-token"})
@EnabledIfSystemProperty(named = "cluster.test.mysql", matches = "true")
@Transactional
class ManagementTests {

    private final ObjectMapper objectMapper;
    private final JdbcClient jdbcClient;
    private final MockMvc mockMvc;

    /** 使用应用上下文中的真实 MVC 配置和事务组件。 */
    @Autowired
    ManagementTests(WebApplicationContext context, ObjectMapper objectMapper, JdbcClient jdbcClient) {
        this.objectMapper = objectMapper;
        this.jdbcClient = jdbcClient;
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @Test
    @DisplayName("文本字段拒绝数字，版本拒绝负数、浮点数、字符串和超出 long 的整数")
    void rejectCoercionBeforeLookingUpThePlan() throws Exception {
        mockMvc.perform(post("/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jobName":123,"cronExpression":"0 0 8 * * *"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("jobName 必须为 1 到 128 个字符"));
        for (String version : new String[]{"-1", "0.0", "\"0\"", "null", "9223372036854775808", "true"}) {
            mockMvc.perform(post("/jobs/1/pause").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"version\":" + version + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value("请提供非负整数 version"));
        }
    }

    @Test
    @DisplayName("计划名按 Unicode 码点先检查长度再去首尾空白，忽略客户端传入的状态和版本")
    void preserveTextAndServerControlledFields() throws Exception {
        String name = "🚀".repeat(128);
        JsonNode plan = createJob(name);
        assertThat(plan.path("jobName").asString()).isEqualTo(name);
        mockMvc.perform(post("/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jobName":" %s","cronExpression":"0 0 8 * * *"}
                                """.formatted(name)))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/jobs").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jobName":"  提醒 ","cronExpression":" 0 0 8 * * * ","enabled":false,"version":99}
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.jobName").value("提醒"))
                .andExpect(jsonPath("$.cronExpression").value("0 0 8 * * *"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.version").value(0))
                .andExpect(jsonPath("$.shardId").doesNotExist());
    }

    @Test
    @DisplayName("重试编号只允许正整数，在查询执行之前拒绝错误类型和溢出值")
    void rejectInvalidExpectedAttempt() throws Exception {
        for (String expected : new String[]{"0", "1.0", "\"1\"", "null", "2147483648", "true", "[]"}) {
            mockMvc.perform(post("/executions/42/retry-now").header("X-Admin-Token", "management-test-token")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"expectedAttempt\":" + expected + "}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value("请提供正整数 expectedAttempt"));
        }
    }

    @Test
    @DisplayName("执行历史先校验游标，区分不存在的计划与尚未执行的计划")
    void distinguishMissingPlanAndEmptyHistory() throws Exception {
        mockMvc.perform(get("/jobs/0/executions?beforeExecutionId=0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("limit 取 1 到 100，游标必须为正数"));
        mockMvc.perform(get("/jobs/9223372036854775807/executions"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("计划不存在"));
        long jobId = createJob("新建").get("jobId").longValue();
        assertThat(read("/jobs/" + jobId + "/executions").size()).isZero();
    }

    @Test
    @DisplayName("绑定已核验脚本需要管理凭据，旧客户端编辑名称保留原程序配置")
    void onlyAdminCanBindAReadyScriptAndLegacyEditsPreserveItsSettings() throws Exception {
        long asset = register("READY");
        String plan = """
                {"jobName":"日报","cronExpression":"0 0 8 * * *","executionMode":"PYTHON",
                 "resourceId":"%d","arguments":["含 空格", "", "--literal"]}
                """;
        mockMvc.perform(post("/jobs").contentType("application/json").content(plan.formatted(asset)))
                .andExpect(status().isForbidden());
        for (long invalid : new long[]{register("PREPARING"), register("FAILED"), Long.MAX_VALUE}) {
            mockMvc.perform(post("/jobs").header("X-Admin-Token", "management-test-token")
                            .contentType("application/json").content(plan.formatted(invalid)))
                    .andExpect(status().isBadRequest());
        }
        JsonNode created = objectMapper.readTree(mockMvc.perform(post("/jobs")
                        .header("X-Admin-Token", "management-test-token")
                        .contentType("application/json").content(plan.formatted(asset)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray());
        String path = "/jobs/" + created.get("jobId").asString();
        assertThat(created.get("executionMode").asString()).isEqualTo("PYTHON");
        assertThat(created.get("resourceId").asString()).isEqualTo(Long.toString(asset));
        assertThat(created.get("timeoutSeconds").asInt()).isEqualTo(300);
        assertThat(created.get("maxAttempts").asInt()).isOne();
        assertThat(read(path + "/executions").size()).isZero();
        String rename = """
                {"jobName":"日报改名","cronExpression":"0 0 8 * * *","version":0}
                """;
        mockMvc.perform(put(path).contentType("application/json").content(rename)).andExpect(status().isForbidden());
        mockMvc.perform(post(path + "/pause").contentType("application/json").content(rename))
                .andExpect(status().isForbidden());
        mockMvc.perform(put(path).header("X-Admin-Token", "management-test-token")
                .contentType("application/json").content(rename)).andExpect(status().isOk());
        JsonNode edited = read(path);
        assertThat(edited.get("resourceId")).isEqualTo(created.get("resourceId"));
        assertThat(edited.get("arguments")).isEqualTo(objectMapper.readTree("[\"含 空格\",\"\",\"--literal\"]"));
        assertThat(edited.get("nextFireTime")).isEqualTo(created.get("nextFireTime"));
    }

    @Test
    @DisplayName("程序参数、超时或尝试上限无效时拒绝创建计划")
    void rejectInvalidProgramSettingsBeforeScheduling() throws Exception {
        long asset = register("READY");
        String plan = """
                {"jobName":"日报","cronExpression":"0 0 8 * * *","executionMode":"PYTHON",
                 "resourceId":"%d",%s}
                """;
        for (String invalid : new String[]{"\"arguments\":\"a b\"", "\"arguments\":[1]", "\"arguments\":[\"\\u0000\"]",
                "\"arguments\":[\"" + "报".repeat(22000) + "\"]", "\"timeoutSeconds\":0", "\"timeoutSeconds\":1.5",
                "\"maxAttempts\":0", "\"maxAttempts\":4", "\"maxAttempts\":null"}) {
            mockMvc.perform(post("/jobs").header("X-Admin-Token", "management-test-token")
                            .contentType("application/json").content(plan.formatted(asset, invalid)))
                    .andExpect(status().isBadRequest());
        }
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM scheduler_job WHERE resource_id=?")
                .param(asset).query(Long.class).single()).isZero();
    }

    private long register(String state) {
        String id = UUID.randomUUID().toString();
        jdbcClient.sql("""
                INSERT INTO program_resource (request_id,file_name,entry_point,size_bytes,sha256,bucket,object_key,
                                              created_at,status)
                VALUES (?,'daily.py','daily.py',4,SHA2('pass',256),'test',?,UTC_TIMESTAMP(),?)
                """).params(id, id, state).update();
        return jdbcClient.sql("SELECT resource_id FROM program_resource WHERE request_id=?")
                .param(id).query(Long.class).single();
    }

    @Test
    @DisplayName("暂停计划可手动执行，编辑后重复请求仍使用原快照并返回原执行")
    void replayOfPausedRunReturnsTheSameExecutionAndKeepsTheOldSnapshot() throws Exception {
        long old = register("READY");
        String payload = """
                {"jobName":"日报","version":%d,"cronExpression":"0 0 8 * * *","executionMode":"PYTHON",
                 "resourceId":"%d","arguments":["%s"],"timeoutSeconds":%d,"maxAttempts":%d}
                """;
        String token = "management-test-token";
        JsonNode job = objectMapper.readTree(mockMvc.perform(post("/jobs").header("X-Admin-Token", token)
                        .contentType("application/json").content(payload.formatted(0, old, "上 月", 44, 2)))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray());
        String path = "/jobs/" + job.get("jobId").asString();
        mockMvc.perform(post(path + "/pause").header("X-Admin-Token", token)
                .contentType("application/json").content("{\"version\":0}")).andExpect(status().isOk());
        String body = "{\"requestId\":\"eb08607a-fcc5-4da5-ba4c-0435b7152fb9\",\"version\":1}";
        mockMvc.perform(post(path + "/run-now").contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        JsonNode before = read(path);
        String original = runNow(path, body);
        assertThat(read(path)).isEqualTo(before);
        String edited = payload.formatted(1, register("READY"), "本月", 10, 1);
        mockMvc.perform(put(path).header("X-Admin-Token", token)
                .contentType("application/json").content(edited)).andExpect(status().isOk());
        mockMvc.perform(put(path).header("X-Admin-Token", token)
                .contentType("application/json").content(edited)).andExpect(status().isConflict());
        assertThat(runNow(path, body)).isEqualTo(original);
        mockMvc.perform(post(path + "/run-now").header("X-Admin-Token", token)
                .contentType("application/json").content(body.replace("eb08607a", "eb08607b")))
                .andExpect(status().isConflict());
        assertThat(read(path + "/executions").size()).isOne();
        assertThat(read(path).get("nextFireTime")).isEqualTo(job.get("nextFireTime"));
        String execution = "/executions/" + original;
        JsonNode detail = read(execution);
        assertThat(detail.get("triggerType").asString()).isEqualTo("MANUAL");
        assertThat(detail.get("scheduledTime").isNull()).isTrue();
        assertThat(detail.get("triggeredAt").asString()).endsWith("Z");
        assertThat(detail.get("resourceId").asString()).isEqualTo(Long.toString(old));
        assertThat(detail.get("arguments").get(0).asString()).isEqualTo("上 月");
        assertThat(detail.get("timeoutSeconds").asInt()).isEqualTo(44);
        assertThat(detail.get("maxAttempts").asInt()).isEqualTo(2);
        mockMvc.perform(post(execution + "/cancel")).andExpect(status().isForbidden());
        mockMvc.perform(post(execution + "/cancel").header("X-Admin-Token", token)).andExpect(status().isOk());
        assertThat(read(execution).get("status").asString()).isEqualTo("CANCELLED");
    }

    private String runNow(String path, String body) throws Exception {
        byte[] bytes = mockMvc.perform(post(path + "/run-now").header("X-Admin-Token", "management-test-token")
                .contentType("application/json").content(body)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readTree(bytes).get("executionId").asString();
    }

    @Test
    @DisplayName("同秒定时推进不使已确认的手动执行失效")
    void aScheduledAdvanceDoesNotInvalidateTheConfirmedManualRun(@Autowired ClusterLeases leases,
            @Autowired ShardAllocator allocator, @Autowired MySqlJobScheduler scheduler) throws Exception {
        JsonNode job = createJob("同秒试跑");
        long jobId = job.get("jobId").asLong();
        leases.heartbeat();
        allocator.balance(leases.elect(0));
        jdbcClient.sql("UPDATE scheduler_job SET next_fire_time=UTC_TIMESTAMP() WHERE job_id=?")
                .param(jobId).update();
        ScheduledJob due = scheduler.findDueJobs(100).stream().filter(x -> x.jobDefinition().jobId() == jobId)
                .findFirst().orElseThrow();
        assertThat(scheduler.tryClaim(due)).isPresent();
        String path = "/jobs/" + jobId;
        String confirmed = "{\"requestId\":\"52d401a7-4d5b-40c4-99f7-8c68ecfa66f5\",\"version\":0}";
        JsonNode scheduled = read(path);
        assertThat(scheduled.get("version").asLong()).isOne();
        String executionId = runNow(path, confirmed);
        assertThat(runNow(path, confirmed)).isEqualTo(executionId);
        assertThat(read(path)).isEqualTo(scheduled);
        assertThat(jdbcClient.sql("""
                SELECT COUNT(*) FROM job_execution JOIN job_outbox USING(execution_id)
                WHERE job_id=? AND attempt_no=1
                """).param(jobId).query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    @DisplayName("并发重复提交只生成一个手动执行及一条首发消息")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentManualRequestsDoNotAdvanceTheJobOrDuplicateTheFirstMessage() throws Exception {
        JsonNode job = createJob("并发试跑");
        long jobId = job.get("jobId").asLong();
        String path = "/jobs/" + jobId;
        CyclicBarrier start = new CyclicBarrier(6);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> replies = IntStream.range(0, 6).mapToObj(i -> pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return runNow(path, "{\"requestId\":\"eb08607a-fcc5-4da5-ba4c-0435b7152fb9\"}");
            })).toList();
            Set<String> ids = new HashSet<>();
            for (Future<String> reply : replies) {
                ids.add(reply.get(10, TimeUnit.SECONDS));
            }
            assertThat(ids).hasSize(1);
            assertThat(read(path)).isEqualTo(job);
            assertThat(jdbcClient.sql("""
                    SELECT COUNT(*) FROM job_execution e JOIN job_outbox o USING(execution_id)
                    WHERE e.job_id=? AND o.attempt_no=1 AND e.scheduled_time IS NULL
                    """).param(jobId).query(Long.class).single()).isOne();
        } finally {
            jdbcClient.sql("DELETE o FROM job_outbox o JOIN job_execution e USING(execution_id) WHERE e.job_id=?")
                    .param(jobId).update();
            jdbcClient.sql("DELETE FROM job_execution WHERE job_id=?").param(jobId).update();
            jdbcClient.sql("DELETE FROM scheduler_job WHERE job_id=?").param(jobId).update();
        }
    }

    @Test
    @DisplayName("立即重试遵循快照尝试上限，只有管理端能读取日志与过期产物")
    void enforceSnapshotRetryLimitAndProtectOutput() throws Exception {
        long jobId = createJob("程序快照").get("jobId").longValue();
        jdbcClient.sql("""
                INSERT INTO job_execution (job_id, job_name, scheduled_time, status, current_attempt, created_at,
                                           next_retry_time, resource_id, max_attempts)
                VALUES (?, '程序快照', '2026-01-01', 'RETRY_WAIT', 1, UTC_TIMESTAMP(), '2099-01-01', 7, 1)
                """).param(jobId).update();
        long executionId = read("/jobs/" + jobId + "/executions").get(0).get("executionId").longValue();
        jdbcClient.sql("""
                INSERT INTO job_attempt (execution_id, attempt_no, shard_id, executor_id, delivery_token, claimed_at,
                                         lease_until, max_run_until, finished_at, result, exit_code, started_at, ended_at)
                VALUES (?, 1, 0, UUID(), UUID(), '2026-01-01', UTC_TIMESTAMP(), UTC_TIMESTAMP(),
                        '2026-01-01 00:00:03', 'FAILED', 5, '2026-01-01 00:00:01', '2026-01-01 00:00:01.123')
                """).param(executionId).update();
        jdbcClient.sql("INSERT INTO attempt_output(execution_id,attempt_no,volume_id,collecting) VALUES (?,1,UUID(),0)")
                .param(executionId).update();
        jdbcClient.sql("""
                INSERT INTO attempt_file (file_id, execution_id, attempt_no, kind, file_name, bucket, object_key,
                                          size_bytes, sha256, truncated, status, expires_at)
                VALUES (UUID(), ?, 1, 'ARTIFACT', 'report.csv', 'private', UUID(), 0, SHA2('',256), 0,
                        'READY', '2020-01-01')
                """).param(executionId).update();
        String path = "/executions/" + executionId;
        mockMvc.perform(post(path + "/retry-now").header("X-Admin-Token", "management-test-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedAttempt\":1}"))
                .andExpect(status().isConflict());
        mockMvc.perform(get(path)).andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts[0].durationMillis").value(123))
                .andExpect(jsonPath("$.attempts[0].attemptDurationMillis").value(3000))
                .andExpect(jsonPath("$.outputs").doesNotExist());
        mockMvc.perform(get(path).header("X-Admin-Token", "invalid")).andExpect(status().isForbidden());
        mockMvc.perform(get(path).header("X-Admin-Token", "management-test-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outputs[0].files[0].status").value("EXPIRED"))
                .andExpect(jsonPath("$.outputs[0].files[0].incomplete").value(true))
                .andExpect(jsonPath("$.outputs[0].files[0].objectKey").doesNotExist())
                .andExpect(jsonPath("$.outputs[0].files[0].bucket").doesNotExist());
    }

    /** 只接受有未来时间的六段 Cron，上海早八点对应 UTC 零点。 */
    @Test
    @DisplayName("创建每日计划后按上海时间计算 UTC 触发点，详情与创建响应相同")
    void createAndReadDailySchedule() throws Exception {
        mockMvc.perform(post("/jobs").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"jobName":"提醒","cronExpression":"0 0 0 31 2 *"}
                        """)).andExpect(status().isBadRequest());
        JsonNode job = createJob("提醒");
        assertThat(job.path("jobId").longValue()).isPositive();
        assertThat(job.path("version").longValue()).isZero();
        assertThat(job.path("enabled").booleanValue()).isTrue();
        assertThat(job.path("nextFireTime").asString()).endsWith("T00:00:00Z");
        byte[] response = mockMvc.perform(get("/jobs/{id}", job.path("jobId").longValue()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(objectMapper.readTree(response)).isEqualTo(job);
    }

    /** 验证分页、暂停、旧版本冲突、停用期间改期和恢复计算。 */
    @Test
    @DisplayName("分页、暂停和恢复均遵循计划版本，恢复使用新的触发规则")
    void updateOnlyTheVersionReadAndResumeWithTheNewCron() throws Exception {
        long jobId = createJob("原计划").get("jobId").longValue();
        long nextId = createJob("下一条").get("jobId").longValue();
        byte[] page = mockMvc.perform(get("/jobs?limit=1&afterJobId=" + jobId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(objectMapper.readTree(page).get(0).get("jobId").longValue()).isEqualTo(nextId);
        String path = "/jobs/" + jobId;
        mockMvc.perform(post(path + "/pause").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0}")).andExpect(status().isOk());
        mockMvc.perform(post(path + "/resume").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0}")).andExpect(status().isConflict());
        byte[] edited = mockMvc.perform(put(path).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"jobName":"新名称","cronExpression":"0 0 10 * * *","version":1}
                        """)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(objectMapper.readTree(edited).get("enabled").booleanValue()).isFalse();
        byte[] resumed = mockMvc.perform(post(path + "/resume").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":2}")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        JsonNode job = objectMapper.readTree(resumed);
        assertThat(job.get("enabled").booleanValue()).isTrue();
        assertThat(job.get("version").longValue()).isEqualTo(3);
        assertThat(job.get("nextFireTime").asString()).endsWith("T02:00:00Z");
        mockMvc.perform(get("/jobs?limit=-1")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/jobs/9223372036854775807")).andExpect(status().isNotFound());
    }

    /** 同一计划按执行编号倒序翻页，取消重试保留历史，运行中的执行不能强停。 */
    @Test
    @DisplayName("取消待重试执行保留尝试历史，重复取消幂等且禁止取消运行中的执行")
    void cancelOnlyPendingExecutionsAndKeepTheAttemptHistory() throws Exception {
        long jobId = createJob("新名称").get("jobId").longValue();
        jdbcClient.sql("""
                INSERT INTO job_execution (job_id, job_name, scheduled_time, status, current_attempt,
                                           created_at, next_retry_time)
                VALUES (?, '旧名称', '2026-01-01', 'RUNNING', 1, UTC_TIMESTAMP(), NULL),
                       (?, '旧名称', '2026-01-02', 'RETRY_WAIT', 1, UTC_TIMESTAMP(), UTC_TIMESTAMP(6))
                """).params(jobId, jobId).update();
        String path = "/jobs/" + jobId + "/executions?limit=1";
        long retryId = read(path).get(0).get("executionId").longValue();
        long runningId = read(path + "&beforeExecutionId=" + retryId).get(0).get("executionId").longValue();
        assertThat(runningId).isLessThan(retryId);
        mockMvc.perform(post("/executions/" + runningId + "/cancel")).andExpect(status().isConflict());
        jdbcClient.sql("""
                INSERT INTO job_attempt (execution_id, attempt_no, shard_id, executor_id, delivery_token, claimed_at,
                                         lease_until, max_run_until, finished_at, result, error_message)
                VALUES (?, 1, 0, UUID(), UUID(), UTC_TIMESTAMP(), UTC_TIMESTAMP(), UTC_TIMESTAMP(),
                        UTC_TIMESTAMP(), 'FAILED', '打印失败')
                """).param(retryId).update();
        String detail = "/executions/" + retryId;
        assertThat(read(detail).get("nextRetryTime").asString()).endsWith("Z");
        // 模拟取消响应丢失，调用方重新提交同一请求。
        for (int request = 0; request < 2; request++) {
            mockMvc.perform(post(detail + "/cancel")).andExpect(status().isOk());
        }
        JsonNode execution = read(detail);
        assertThat(execution.get("jobName").asString()).isEqualTo("旧名称");
        assertThat(execution.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(execution.get("nextRetryTime").isNull()).isTrue();
        assertThat(execution.get("attempts").get(0).get("errorMessage").asString()).isEqualTo("打印失败");
        assertThat(read("/jobs/" + jobId).get("enabled").booleanValue()).isTrue();
    }

    @Test
    @DisplayName("立即重试只提前当前尝试的重试时间，重复请求不生成新尝试")
    void retryOnlyAdvancesTheObservedWaitingAttempt() throws Exception {
        long jobId = createJob("提醒").get("jobId").longValue();
        jdbcClient.sql("""
                INSERT INTO job_execution (job_id, job_name, scheduled_time, status, current_attempt,
                                           created_at, next_retry_time)
                VALUES (?, '提醒', '2026-01-01', 'RETRY_WAIT', 2, UTC_TIMESTAMP(), '2099-01-01')
                """).param(jobId).update();
        String path = "/executions/" + read("/jobs/" + jobId + "/executions").get(0).get("executionId").longValue();
        mockMvc.perform(post(path + "/retry-now").header("X-Admin-Token", "management-test-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedAttempt\":1}"))
                .andExpect(status().isConflict());
        assertThat(read(path).get("nextRetryTime").asString()).startsWith("2099");
        JsonNode advanced = null;
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post(path + "/retry-now").header("X-Admin-Token", "management-test-token")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"expectedAttempt\":2}"))
                    .andExpect(status().isOk());
            JsonNode execution = read(path);
            assertThat(execution.get("nextRetryTime").asString()).doesNotStartWith("2099");
            assertThat(execution.get("currentAttempt").intValue()).isEqualTo(2);
            assertThat(execution.get("status").asString()).isEqualTo("RETRY_WAIT");
            if (advanced != null) {
                assertThat(execution).isEqualTo(advanced);
            }
            advanced = execution;
        }
        mockMvc.perform(post(path + "/cancel")).andExpect(status().isOk());
        mockMvc.perform(post(path + "/retry-now").header("X-Admin-Token", "management-test-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedAttempt\":2}"))
                .andExpect(status().isConflict());
    }

    /** 读取指定路径的成功响应，将 UTF-8 内容还原为 JSON。 */
    private JsonNode read(String path) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get(path)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
    }

    /** 创建指定名称的每日任务，返回服务端计划视图。 */
    private JsonNode createJob(String name) throws Exception {
        byte[] response = mockMvc.perform(post("/jobs").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"jobName":"%s","cronExpression":"0 0 8 * * *"}
                        """.formatted(name))).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readTree(response);
    }
}
