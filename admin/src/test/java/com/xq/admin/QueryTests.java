package com.xq.admin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:queries;MODE=MySQL")
@AutoConfigureMockMvc
class QueryTests {
    @Autowired MockMvc http;
    @Autowired JdbcClient jdbc;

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
                    failure_count BIGINT, last_error VARCHAR, created_at DATETIME, next_send_at DATETIME,
                    sent_at DATETIME, claim_token VARCHAR);
                INSERT INTO job_outbox VALUES
                    (701, 42, 1, 'SENT', 0, NULL, '2026-12-20', NULL, '2026-12-20', 'secret'),
                    (702, 42, 2, 'SENT', 0, NULL, '2026-12-20', NULL, '2026-12-20', 'secret')
                """).update();
    }

    @Test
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
    void historyValidatesLimitsAndDistinguishesEmptyFromMissingPlans() throws Exception {
        read("/api/jobs/3/executions").andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        read("/api/jobs/99/executions").andExpect(status().isNotFound());
        read("/api/jobs/0/executions").andExpect(status().isBadRequest());
        read("/api/jobs/1/executions?limit=101").andExpect(status().isBadRequest());
        read("/api/jobs/1/executions?limit=0").andExpect(status().isBadRequest());
        read("/api/jobs/1/executions?beforeExecutionId=0").andExpect(status().isBadRequest());
    }

    @Test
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
    void trackExecutionAcrossAttemptsAndMessagesWithoutExposingCredentials() throws Exception {
        read("/api/executions?status=SUCCESS&status=FAILED&executorId=worker")
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].executionId").value(42))
                .andExpect(jsonPath("$.items[0].lastError").value("打印失败"));
        read("/api/executions/42").andExpect(jsonPath("$.attempts[0].messageId").value(701))
                .andExpect(jsonPath("$.attempts[1].executorId").value("worker"))
                .andExpect(jsonPath("$.attempts[1].deliveryToken").doesNotExist());
        read("/api/messages?executionId=42&attemptNo=2&status=SENT")
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].messageId").value(702))
                .andExpect(jsonPath("$.items[0].claimToken").doesNotExist());
        read("/api/executions/99").andExpect(status().isNotFound());
    }

    @Test
    void filtersBeforePagingAndExcludesRegisteredJobsByDefault() throws Exception {
        read("/api/jobs?page=2").andExpect(status().isOk()).andExpect(jsonPath("$.total").value(21))
                .andExpect(jsonPath("$.items[0].jobId").value(21));
        read("/api/jobs?keyword=21").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].nextFireTime").value("2026-12-20T16:00:00Z"));
        read("/api/jobs?batchId=demo").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].batchId").value("demo"));
        read("/api/jobs?size=101").andExpect(status().isBadRequest());
    }
}
