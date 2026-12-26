package com.xq.litescheduler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 通过 HTTP 接口验证独立 MySQL 库中的计划生命周期和执行历史，每例结束回滚。 */
@SpringBootTest(properties = {"litescheduler.dispatch.enabled=false", "litescheduler.background.enabled=false",
        "console.token=management-test-token"})
@EnabledIfSystemProperty(named = "cluster.test.mysql", matches = "true")
@Transactional
class ManagementTests {

    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcClient jdbcClient;
    private MockMvc mockMvc;

    /** 使用应用上下文中的真实 MVC 配置和事务组件。 */
    @BeforeEach
    void Prepare(@Autowired WebApplicationContext context) {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    /** 只接受有未来时间的六段 Cron，上海早八点对应 UTC 零点。 */
    @Test
    void CreateAndReadDailySchedule() throws Exception {
        mockMvc.perform(post("/jobs").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"jobName":"提醒","cronExpression":"0 0 0 31 2 *"}
                        """)).andExpect(status().isBadRequest());
        JsonNode job = CreateJob("提醒");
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
    void UpdateOnlyTheVersionReadAndResumeWithTheNewCron() throws Exception {
        long jobId = CreateJob("原计划").get("jobId").longValue();
        long nextId = CreateJob("下一条").get("jobId").longValue();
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
    void CancelOnlyPendingExecutionsAndKeepTheAttemptHistory() throws Exception {
        long jobId = CreateJob("新名称").get("jobId").longValue();
        jdbcClient.sql("""
                INSERT INTO job_execution (job_id, job_name, scheduled_time, status, current_attempt,
                                           created_at, next_retry_time)
                VALUES (?, '旧名称', '2026-01-01', 'RUNNING', 1, UTC_TIMESTAMP(), NULL),
                       (?, '旧名称', '2026-01-02', 'RETRY_WAIT', 1, UTC_TIMESTAMP(), UTC_TIMESTAMP(6))
                """).params(jobId, jobId).update();
        String path = "/jobs/" + jobId + "/executions?limit=1";
        long retryId = Read(path).get(0).get("executionId").longValue();
        long runningId = Read(path + "&beforeExecutionId=" + retryId).get(0).get("executionId").longValue();
        assertThat(runningId).isLessThan(retryId);
        mockMvc.perform(post("/executions/" + runningId + "/cancel")).andExpect(status().isConflict());
        jdbcClient.sql("""
                INSERT INTO job_attempt (execution_id, attempt_no, shard_id, executor_id, delivery_token, claimed_at,
                                         lease_until, max_run_until, finished_at, result, error_message)
                VALUES (?, 1, 0, UUID(), UUID(), UTC_TIMESTAMP(), UTC_TIMESTAMP(), UTC_TIMESTAMP(),
                        UTC_TIMESTAMP(), 'FAILED', '打印失败')
                """).param(retryId).update();
        String detail = "/executions/" + retryId;
        assertThat(Read(detail).get("nextRetryTime").asString()).endsWith("Z");
        // 模拟取消响应丢失，调用方重新提交同一请求。
        for (int request = 0; request < 2; request++) {
            mockMvc.perform(post(detail + "/cancel")).andExpect(status().isOk());
        }
        JsonNode execution = Read(detail);
        assertThat(execution.get("jobName").asString()).isEqualTo("旧名称");
        assertThat(execution.get("status").asString()).isEqualTo("CANCELLED");
        assertThat(execution.get("nextRetryTime").isNull()).isTrue();
        assertThat(execution.get("attempts").get(0).get("errorMessage").asString()).isEqualTo("打印失败");
        assertThat(Read("/jobs/" + jobId).get("enabled").booleanValue()).isTrue();
    }

    @Test
    void RetryOnlyAdvancesTheObservedWaitingAttempt() throws Exception {
        long jobId = CreateJob("提醒").get("jobId").longValue();
        jdbcClient.sql("""
                INSERT INTO job_execution (job_id, job_name, scheduled_time, status, current_attempt,
                                           created_at, next_retry_time)
                VALUES (?, '提醒', '2026-01-01', 'RETRY_WAIT', 2, UTC_TIMESTAMP(), '2099-01-01')
                """).param(jobId).update();
        String path = "/executions/" + Read("/jobs/" + jobId + "/executions").get(0).get("executionId").longValue();
        mockMvc.perform(post(path + "/retry-now").header("X-Admin-Token", "management-test-token")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expectedAttempt\":1}"))
                .andExpect(status().isConflict());
        assertThat(Read(path).get("nextRetryTime").asString()).startsWith("2099");
        JsonNode advanced = null;
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post(path + "/retry-now").header("X-Admin-Token", "management-test-token")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"expectedAttempt\":2}"))
                    .andExpect(status().isOk());
            JsonNode execution = Read(path);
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
    private JsonNode Read(String path) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get(path)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
    }

    /** 创建指定名称的每日任务，返回服务端计划视图。 */
    private JsonNode CreateJob(String name) throws Exception {
        byte[] response = mockMvc.perform(post("/jobs").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"jobName":"%s","cronExpression":"0 0 8 * * *"}
                        """.formatted(name))).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readTree(response);
    }
}
