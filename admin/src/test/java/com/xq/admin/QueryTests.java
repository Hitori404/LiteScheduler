package com.xq.admin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 在独立内存库验证控制台对外查询协议及过滤、排序语义。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:queries;MODE=MySQL")
@AutoConfigureMockMvc
class QueryTests {
    private final MockMvc http;
    private final JdbcClient jdbc;

    @Autowired
    QueryTests(MockMvc http, JdbcClient jdbc) {
        this.http = http;
        this.jdbc = jdbc;
    }

    ResultActions read(String path) throws Exception {
        return http.perform(get(path).header("Host", "localhost:8090"));
    }

    @BeforeEach
    void data() {
        jdbc.sql("DROP ALL OBJECTS").update();
        jdbc.sql("""
                CREATE TABLE scheduler_job (job_id BIGINT PRIMARY KEY, job_name VARCHAR, cron_expression VARCHAR,
                  next_fire_time DATETIME, enabled BOOLEAN, version BIGINT, shard_id INT);
                CREATE TABLE benchmark_job (job_id BIGINT PRIMARY KEY, batch_id VARCHAR);
                INSERT INTO scheduler_job SELECT X, CONCAT('任务',X), '0 * * * * *', '2026-12-20 16:00:00', TRUE, 0, 1
                    FROM SYSTEM_RANGE(1,22);
                INSERT INTO benchmark_job VALUES (22, 'demo');
                CREATE TABLE job_execution (execution_id BIGINT PRIMARY KEY, job_id BIGINT, job_name VARCHAR,
                  scheduled_time DATETIME, status VARCHAR, current_attempt INT, next_retry_time DATETIME);
                INSERT INTO job_execution VALUES
                    (41, 1, '旧名称', '2026-12-20 15:59:59', 'RETRY_WAIT', 1, '2026-12-20 16:05:00'),
                    (42, 1, '旧名称', '2026-12-20 16:00:00', 'SUCCESS', 2, NULL),
                    (43, 22, '压测', '2026-12-20 16:00:00', 'SUCCESS', 1, NULL),
                    (44, 2, '任务2', '2026-12-20 16:01:00', 'FAILED', 3, NULL);
                CREATE TABLE job_attempt (execution_id BIGINT, attempt_no INT, result VARCHAR, error_message VARCHAR,
                    executor_id VARCHAR, claimed_at DATETIME, finished_at DATETIME, delivery_token VARCHAR);
                INSERT INTO job_attempt VALUES
                    (42, 1, 'FAILED', '打印失败', 'worker', '2026-12-20', '2026-12-20', 'secret'),
                    (42, 2, 'SUCCESS', NULL, 'worker', '2026-12-20', '2026-12-20', 'secret');
                CREATE TABLE job_outbox (message_id BIGINT, execution_id BIGINT, attempt_no INT, status VARCHAR,
                    failure_count BIGINT, last_error VARCHAR, created_at DATETIME(6), next_send_at DATETIME(6),
                    sent_at DATETIME(6), claim_token VARCHAR);
                INSERT INTO job_outbox VALUES
                    (701, 42, 1, 'SENT', 0, NULL, '2026-12-20', NULL, '2026-12-20', 'secret'),
                    (702, 42, 2, 'SENT', 0, NULL, '2026-12-20', NULL, '2026-12-20', 'secret')
                """).update();
    }

    @Test
    @DisplayName("新执行插入后仍能用完整长整型游标续查历史")
    void historyContinuesByExecutionIdWhenNewRowsArrive() throws Exception {
        String history = "/api/jobs/1/executions?limit=1";
        read(history).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].executionId").value(42))
                .andExpect(jsonPath("$[0].scheduledTime").value("2026-12-20T16:00:00Z"));
        jdbc.sql("""
                INSERT INTO job_execution VALUES
                    (9007199254740993, 1, '新名称', '2026-12-19 16:00:00', 'WAITING', 1, NULL)
                """).update();
        read(history).andExpect(jsonPath("$[0].executionId").value(9007199254740993L));
        read(history + "&beforeExecutionId=9007199254740993").andExpect(jsonPath("$[0].executionId").value(42));
        read(history + "&beforeExecutionId=42").andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].executionId").value(41))
                .andExpect(jsonPath("$[0].jobName").value("旧名称"))
                .andExpect(jsonPath("$[0].nextRetryTime").value("2026-12-20T16:05:00.000000Z"));
        read(history + "&beforeExecutionId=41").andExpect(jsonPath("$").isEmpty());
    }

    @Test
    @DisplayName("历史校验页长和游标，区分空历史与计划不存在")
    void historyValidatesLimitsAndDistinguishesEmptyFromMissingPlans() throws Exception {
        read("/api/jobs/3/executions").andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        read("/api/jobs/99/executions").andExpect(status().isNotFound());
        read("/api/jobs/0/executions").andExpect(status().isBadRequest());
        read("/api/jobs/1/executions?limit=101").andExpect(status().isBadRequest());
        read("/api/jobs/1/executions?limit=0").andExpect(status().isBadRequest());
        read("/api/jobs/1/executions?beforeExecutionId=0").andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("概览与执行明细按同一上海自然日的左闭右开范围筛选")
    void overviewAndDrilldownUseTheSameHalfOpenShanghaiDay() throws Exception {
        String range = "?from=2026-12-20T16:00:00Z&to=2026-12-20T16:02:00Z";
        read("/api/overview" + range + "&bucket=minute")
                .andExpect(status().isOk()).andExpect(jsonPath("$.jobCount").value(21))
                .andExpect(jsonPath("$.statusCounts.SUCCESS").value(1))
                .andExpect(jsonPath("$.statusCounts.RETRY_WAIT").value(0))
                .andExpect(jsonPath("$.retryWaiting").value(1))
                .andExpect(jsonPath("$.buckets.length()").value(2))
                .andExpect(jsonPath("$.buckets[0].statusCounts.SUCCESS").value(1))
                .andExpect(jsonPath("$.buckets[1].statusCounts.FAILED").value(1))
                .andExpect(jsonPath("$.recentExecutions[0].executionId").value(44));
        read("/api/executions" + range).andExpect(jsonPath("$.total").value(2));
        read("/api/overview" + range + "&includeBenchmarks=true")
                .andExpect(jsonPath("$.jobCount").value(22))
                .andExpect(jsonPath("$.statusCounts.SUCCESS").value(2));
    }

    @Test
    @DisplayName("按执行器和多个状态寻找尝试及消息，保留错误并隐藏凭证")
    void trackExecutionAcrossAttemptsAndMessagesWithoutExposingCredentials() throws Exception {
        read("/api/executions?status=SUCCESS&status=FAILED&executorId=worker")
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].executionId").value(42))
                .andExpect(jsonPath("$.items[0].lastError").value("打印失败"));
        read("/api/executions/42").andExpect(jsonPath("$.executionId").value(42))
                .andExpect(jsonPath("$.source").value("database"))
                .andExpect(jsonPath("$.attempts[0].messageId").value(701))
                .andExpect(jsonPath("$.attempts[1].executorId").value("worker"))
                .andExpect(jsonPath("$.attempts[1].deliveryToken").doesNotExist());
        read("/api/messages?executionId=42&attemptNo=2&status=SENT")
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].messageId").value(702))
                .andExpect(jsonPath("$.items[0].claimToken").doesNotExist());
        read("/api/executions/99").andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("任务先过滤后分页，默认剔除压测计划并允许显式查询批次")
    void filtersBeforePagingAndExcludesRegisteredJobsByDefault() throws Exception {
        read("/api/jobs?page=2").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.items[0].jobId").value(21));
        read("/api/jobs?keyword=21").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].nextFireTime").value("2026-12-20T16:00:00Z"));
        read("/api/jobs?batchId=demo").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].batchId").value("demo"));
        read("/api/jobs?size=101").andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("消息默认包含压测批次，过滤后总数、页内顺序与微秒精度一致")
    void messagesKeepBenchmarkDefaultsAndPrecision() throws Exception {
        jdbc.sql("""
                INSERT INTO job_outbox VALUES
                    (703, 43, 1, 'PENDING', 1, '发布失败', '2026-12-20 12:00:00.123456',
                     '2026-12-20 12:00:01.123456', NULL, 'secret')
                """).update();
        read("/api/messages?size=1").andExpect(jsonPath("$.total").value(3))
                .andExpect(jsonPath("$.items[0].messageId").value(703))
                .andExpect(jsonPath("$.items[0].createdAt").value("2026-12-20T12:00:00.123456Z"))
                .andExpect(jsonPath("$.items[0].batchId").value("demo"));
        read("/api/messages?includeBenchmarks=false&size=1&page=2").andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].messageId").value(701));
        read("/api/messages?includeBenchmarks=false&batchId=demo").andExpect(jsonPath("$.total").value(1));
    }

    @Test
    @DisplayName("空时间桶补零，末桶截断，记录在结束时刻不计入")
    void overviewClipsTheLastBucketAndExcludesItsEnd() throws Exception {
        String range = "?from=2026-12-20T15:58:30Z&to=2026-12-20T16:00:00Z";
        read("/api/overview" + range + "&bucket=minute")
                .andExpect(jsonPath("$.buckets.length()").value(2))
                .andExpect(jsonPath("$.buckets[0].statusCounts.RETRY_WAIT").value(0))
                .andExpect(jsonPath("$.buckets[1].statusCounts.RETRY_WAIT").value(1))
                .andExpect(jsonPath("$.buckets[1].to").value("2026-12-20T16:00:00Z"))
                .andExpect(jsonPath("$.statusCounts.SUCCESS").value(0));
        read("/api/executions" + range).andExpect(jsonPath("$.total").value(1));
    }

    @Test
    @DisplayName("查询错误保留 HTTP 状态和 detail 字段")
    void errorsKeepProblemDetails() throws Exception {
        read("/api/jobs?page=0").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("页码从 1 开始，每页 1 至 100 条记录"));
        read("/api/messages?from=2026-12-20T00:00:00Z&to=2026-12-20T00:00:00Z")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("结束时间必须晚于开始时间"));
        read("/api/executions/99").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("执行不存在或明细已清理"));
    }
}
