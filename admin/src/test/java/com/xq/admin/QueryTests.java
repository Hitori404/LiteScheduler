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
                    (702, 42, 2, 'SENT', 0, NULL, '2026-12-20', NULL, '2026-12-20', 'secret');
                ALTER TABLE scheduler_job ADD (resource_id BIGINT, program_arguments VARCHAR,
                    timeout_seconds INT, max_attempts INT DEFAULT 3);
                ALTER TABLE job_execution ADD (created_at DATETIME(6), resource_id BIGINT, program_arguments VARCHAR,
                    timeout_seconds INT, max_attempts INT DEFAULT 3);
                CREATE TABLE attempt_output (execution_id BIGINT, attempt_no INT, collecting BOOLEAN, reason VARCHAR);
                CREATE TABLE attempt_file (execution_id BIGINT, attempt_no INT, file_id VARCHAR, kind VARCHAR,
                    file_name VARCHAR, size_bytes BIGINT, preview VARCHAR, truncated BOOLEAN, status VARCHAR,
                    expires_at DATETIME, object_key VARCHAR);
                ALTER TABLE job_attempt ADD (node_id VARCHAR, exit_code INT, started_at DATETIME(6), ended_at DATETIME(6))
                """).update();
    }

    @Test
    @DisplayName("日志预览保留纯文本和过期状态，隐藏对象键及其他执行的文件")
    void historyKeepsPlainPreviewsAndHidesExpiredFilesAndKeys() throws Exception {
        jdbc.sql("""
                UPDATE job_execution SET resource_id=7 WHERE execution_id=42;
                INSERT INTO attempt_output VALUES (42,1,FALSE,NULL), (42,2,TRUE,NULL);
                INSERT INTO attempt_file VALUES
                  (42,1,'file-1','STDERR','stderr.log',80000,'<b>日志</b>',TRUE,'READY','2020-01-01','private'),
                  (42,1,'file-2','ARTIFACT','report.csv',15,NULL,FALSE,'PENDING','2099-01-01','private'),
                  (43,1,'wrong','STDERR','stderr.log',42,NULL,FALSE,'READY','2099-01-01','private')
                """).update();
        read("/api/executions/42").andExpect(status().isOk())
                .andExpect(jsonPath("$.outputs.length()").value(2))
                .andExpect(jsonPath("$.outputs[1].attemptNo").value(2))
                .andExpect(jsonPath("$.outputs[1].collecting").value(true))
                .andExpect(jsonPath("$.outputs[1].files").isArray())
                .andExpect(jsonPath("$.outputs[1].files").isEmpty())
                .andExpect(jsonPath("$.outputs[0].files.length()").value(2))
                .andExpect(jsonPath("$.outputs[0].files[0].preview").value("<b>日志</b>"))
                .andExpect(jsonPath("$.outputs[0].files[0].truncated").value(true))
                .andExpect(jsonPath("$.outputs[0].files[0].status").value("EXPIRED"))
                .andExpect(jsonPath("$.outputs[0].files[1].status").value("PENDING"))
                .andExpect(jsonPath("$.outputs[0].files[1].incomplete").value(true))
                .andExpect(jsonPath("$.outputs[0].files[1].objectKey").doesNotExist());
    }

    @Test
    @DisplayName("按资源查询暂停计划，手动执行按受理时间展示原始参数与耗时")
    void pausedReferencesAndManualSnapshotsAreQueryableByResourceAndAcceptanceTime() throws Exception {
        jdbc.sql("""
                UPDATE scheduler_job SET enabled=FALSE,resource_id=9007199254740993,
                    program_arguments='["月报", "a b"]',timeout_seconds=60,max_attempts=1 WHERE job_id=1;
                UPDATE job_execution SET resource_id=42,program_arguments='["旧"]',timeout_seconds=300,
                    scheduled_time=NULL,created_at='2026-12-20 16:01:01.000012' WHERE execution_id=42;
                UPDATE job_attempt SET node_id='node-b',exit_code=0,started_at='2026-12-20 16:01:01.000500',
                    ended_at='2026-12-20 16:01:01.050510' WHERE execution_id=42 AND attempt_no=2
                """).update();
        read("/api/jobs?resourceId=9007199254740993")
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].enabled").value(false))
                .andExpect(jsonPath("$.items[0].executionMode").value("PYTHON"))
                .andExpect(jsonPath("$.items[0].resourceId").value("9007199254740993"))
                .andExpect(jsonPath("$.items[0].arguments[1]").value("a b"));
        read("/api/jobs?resourceId=0").andExpect(status().isBadRequest());
        String range = "?from=2026-12-20T16:00:00Z&to=2026-12-20T16:02:00Z";
        read("/api/executions" + range).andExpect(jsonPath("$.items[0].executionId").value(42))
                .andExpect(jsonPath("$.items[0].triggerType").value("MANUAL"));
        read("/api/jobs/1/executions?limit=1")
                .andExpect(jsonPath("$[0].executionId").value(42))
                .andExpect(jsonPath("$[0].triggerType").value("MANUAL"))
                .andExpect(jsonPath("$[0].triggeredAt").value("2026-12-20T16:01:01.000012Z"))
                .andExpect(jsonPath("$[0].executionMode").value("PYTHON"))
                .andExpect(jsonPath("$[0].arguments[0]").value("旧"))
                .andExpect(jsonPath("$[0].maxAttempts").value(3));
        read("/api/overview" + range + "&bucket=minute")
                .andExpect(jsonPath("$.buckets[1].statusCounts.SUCCESS").value(1));
        read("/api/executions/42").andExpect(jsonPath("$.triggeredAt").value("2026-12-20T16:01:01.000012Z"))
                .andExpect(jsonPath("$.resourceId").value("42")).andExpect(jsonPath("$.arguments[0]").value("旧"))
                .andExpect(jsonPath("$.timeoutSeconds").value(300)).andExpect(jsonPath("$.maxAttempts").value(3))
                .andExpect(jsonPath("$.attempts[1].nodeId").value("node-b"))
                .andExpect(jsonPath("$.attempts[1].exitCode").value(0))
                .andExpect(jsonPath("$.attempts[1].durationMillis").value(50))
                .andExpect(jsonPath("$.attempts[0].attemptDurationMillis").value(0))
                .andExpect(jsonPath("$.attempts[0].durationMillis").doesNotExist())
                .andExpect(jsonPath("$.attempts[0].exitCode").doesNotExist());
    }

    @Test
    @DisplayName("新执行插入后仍能用完整长整型游标续查历史")
    void historyContinuesByExecutionIdWhenNewRowsArrive() throws Exception {
        String history = "/api/jobs/1/executions?limit=1";
        read(history).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].executionId").value(42))
                .andExpect(jsonPath("$[0].scheduledTime").value("2026-12-20T16:00:00Z"));
        jdbc.sql("""
                INSERT INTO job_execution
                    (execution_id, job_id, job_name, scheduled_time, status, current_attempt, next_retry_time) VALUES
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
    @DisplayName("按文件名、长整型编号及原始请求查询脚本，不暴露存储元数据")
    void findProgramsByLiteralNameIdOrOriginalRequestWithoutExposingStorage() throws Exception {
        jdbc.sql("""
                CREATE TABLE program_resource (resource_id BIGINT PRIMARY KEY, request_id VARCHAR,
                  file_name VARCHAR, entry_point VARCHAR, size_bytes BIGINT, status VARCHAR,
                  failure_reason VARCHAR, created_at DATETIME, object_key VARCHAR, bucket VARCHAR, sha256 VARCHAR);
                INSERT INTO program_resource VALUES
                  (2, 'c2cf674d-a9da-476f-8d54-49f51b194e82', 'ab.py', 'ab.py', 9, 'PREPARING', NULL,
                   '2026-12-27 01:00:00', 'hidden', 'private', 'secret'),
                  (3, 'a4762494-f1d2-4574-93e2-df57d66942a5', 'a_b.py', 'a_b.py', 9, 'READY', NULL,
                   '2026-12-27 02:00:00', 'hidden', 'private', 'secret'),
                  (9007199254740993, '36594e3e-f731-461b-bccc-e1a3b55c951a', 'a_b.py', 'a_b.py', 16,
                   'FAILED', '程序文件保存失败', '2026-12-27 03:00:00', 'hidden', 'private', 'secret')
                """).update();
        read("/api/resources?fileName=a_b&size=1").andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2))
                .andExpect(jsonPath("$.items[0].resourceId").value("9007199254740993"))
                .andExpect(jsonPath("$.items[0].entryPoint").value("a_b.py"))
                .andExpect(jsonPath("$.items[0].status").value("FAILED"))
                .andExpect(jsonPath("$.items[0].failureReason").value("程序文件保存失败"))
                .andExpect(jsonPath("$.items[0].createdAt").value("2026-12-27T03:00:00Z"))
                .andExpect(jsonPath("$.items[0].objectKey").doesNotExist())
                .andExpect(jsonPath("$.items[0].bucket").doesNotExist())
                .andExpect(jsonPath("$.items[0].sha256").doesNotExist());
        read("/api/resources?resourceId=9007199254740993").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].sizeBytes").value(16));
        read("/api/resources?requestId=a4762494-f1d2-4574-93e2-df57d66942a5")
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].resourceId").value("3"));
        read("/api/resources?resourceId=0").andExpect(status().isBadRequest());
        read("/api/resources?readyOnly=true").andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].resourceId").value("3"));
        read("/api/resources?size=101").andExpect(status().isBadRequest());
        read("/api/resources/3/download").andExpect(status().isNotFound());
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
