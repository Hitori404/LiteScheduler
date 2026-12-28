package com.xq.litescheduler;

import com.rabbitmq.client.GetResponse;
import org.springframework.amqp.core.MessageProperties;

import com.xq.litescheduler.executor.RabbitExecutionConsumer;
import com.xq.litescheduler.messaging.MessageDispatcher;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.support.DefaultMessagePropertiesConverter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.HexFormat;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 仅在已执行 deploy/batches.sql 的独立测试库运行。 */
@SpringBootTest(properties = {"spring.rabbitmq.listener.simple.auto-startup=false", "litescheduler.background.enabled=false",
        "litescheduler.dispatch.queue=batch-tests-${random.uuid}",
        "litescheduler.console.enabled=true", "console.token=batch-test"})
@EnabledIfSystemProperty(named = "batches.test.mysql", matches = "true")
@Transactional
class BenchmarkBatchTests {
    private final ObjectMapper mapper;
    private final JdbcClient jdbc;
    MockMvc http;
    final String id = UUID.randomUUID().toString();
    final String batch = "/benchmark-batches/" + id;

    @Autowired
    BenchmarkBatchTests(ObjectMapper mapper, JdbcClient jdbc) {
        this.mapper = mapper;
        this.jdbc = jdbc;
    }

    @BeforeEach
    void setup(@Autowired WebApplicationContext context) {
        http = MockMvcBuilders.webAppContextSetup(context).build();
    }

    MockHttpServletRequestBuilder create(String run, int count) {
        return post("/benchmark-batches").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"runId":"%s","count":%d,"cronExpression":"0 0 8 * * *"}
                        """.formatted(run, count));
    }

    JsonNode success(MockHttpServletRequestBuilder request) throws Exception {
        return mapper.readTree(http.perform(request.header("X-Admin-Token", "batch-test"))
                .andExpect(status().is2xxSuccessful()).andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    @DisplayName("停批只冻结本批登记的计划，重命名后仍受批次约束")
    void stopFreezesOnlyRegisteredJobsAndRetainsTheirIdentityAfterRename() throws Exception {
        String path = "/jobs/" + success(create(id, 1)).path("jobIds").get(0).asString();
        String other = "/jobs/" + success(create(UUID.randomUUID().toString(), 1)).path("jobIds").get(0).asString();
        http.perform(post(path + "/pause").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0}")).andExpect(status().isConflict());
        http.perform(put(path).contentType(MediaType.APPLICATION_JSON).content("""
                {"jobName":"test","version":0,"cronExpression":"* * * * * *"}
                """)).andExpect(status().isConflict());
        success(put(path).contentType(MediaType.APPLICATION_JSON).content("""
                {"jobName":"renamed","version":0,"cronExpression":"0 0 8 * * *"}
                """));
        JsonNode stopped = success(post(batch + "/stop"));
        assertThat(stopped.path("paused").asInt()).isOne();
        assertThat(stopped.path("remaining").asInt()).isZero();
        assertThat(success(post(batch + "/stop"))).isEqualTo(stopped);
        assertThat(success(get(path)).path("enabled").asBoolean()).isFalse();
        assertThat(success(get(other)).path("enabled").asBoolean()).isTrue();
        http.perform(post(path + "/resume").contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":2}")).andExpect(status().isConflict());
    }

    @Test
    @DisplayName("清理核对报告凭据和批次归属，重复操作不影响其他计划")
    void cleanupChecksEvidenceAndIsScopedEvenAfterRenameAndRepeat() throws Exception {
        String path = "/jobs/" + success(create(id, 1)).get("jobIds").get(0).asString();
        String other = "/jobs/" + success(create(UUID.randomUUID().toString(), 1)).get("jobIds").get(0).asString();
        String body = """
                {"jobName":"same name","version":0,"cronExpression":"0 0 8 * * *"}
                """;
        success(put(path).contentType(MediaType.APPLICATION_JSON).content(body));
        String ordinary = "/jobs/" + success(post("/jobs").contentType(MediaType.APPLICATION_JSON)
                .content(body)).get("jobId").asString();
        http.perform(cleanup().header("X-Admin-Token", "batch-test")).andExpect(status().isConflict());
        success(post(batch + "/stop"));
        http.perform(delete(batch + "/details").header("X-Admin-Token", "batch-test")
                .contentType(MediaType.APPLICATION_JSON).content("{\"reportId\":\"" + id + "\"}"))
                .andExpect(status().isConflict());
        assertThat(success(cleanup()).path("counts").path("jobs").asInt()).isOne();
        assertThat(success(cleanup()).path("counts").path("jobs").asInt()).isZero();
        http.perform(get(path)).andExpect(status().isNotFound());
        assertThat(success(get(other)).path("enabled").asBoolean()).isTrue();
        assertThat(success(get(ordinary)).path("enabled").asBoolean()).isTrue();
        assertThat(success(create(id, 1)).path("cleaned").asBoolean()).isTrue();
    }

    MockHttpServletRequestBuilder cleanup() throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("batch-test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String receipt = HexFormat.of().formatHex(mac.doFinal(("saved-cluster-report/" + id)
                .getBytes(StandardCharsets.UTF_8)));
        return delete(batch + "/details").contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"reportId":"%s","receipt":"%s"}
                        """.formatted(id, receipt));
    }

    @Test
    @EnabledIfSystemProperty(named = "batches.test.rabbit", matches = "true")
    @DisplayName("原消息和重发消息均确认后才允许清理批次")
    void cleanupWaitsForBothOriginalAndRepublishedDelivery(@Autowired MessageDispatcher dispatcher,
            @Autowired RabbitTemplate rabbit, @Autowired Queue queue, @Autowired RabbitExecutionConsumer consumer)
            throws Exception {
        String job = success(create(id, 1)).get("jobIds").get(0).asString();
        jdbc.sql("""
                INSERT INTO job_execution (job_id,job_name,scheduled_time,status,current_attempt,created_at)
                VALUES (?,'sample',UTC_TIMESTAMP(),'WAITING',1,UTC_TIMESTAMP())
                """).param(job).update();
        jdbc.sql("""
                INSERT INTO job_outbox (execution_id,attempt_no,status,created_at)
                SELECT execution_id,1,'PENDING',UTC_TIMESTAMP() FROM job_execution WHERE job_id=?
                """).param(job).update();
        assertThat(success(post(batch + "/stop")).get("remaining").asInt()).isOne();
        dispatcher.dispatch();
        // 模拟发布成功、写回结果丢失，租约到期后同一消息再次发送。
        jdbc.sql("""
                UPDATE job_outbox o JOIN job_execution e USING(execution_id)
                SET o.status='CLAIMED',o.lease_until=UTC_TIMESTAMP()-INTERVAL 1 SECOND WHERE e.job_id=?
                """).param(job).update();
        dispatcher.dispatch();
        for (int i = 0; i < 2; i++) {
            http.perform(cleanup().header("X-Admin-Token", "batch-test")).andExpect(status().isConflict());
            rabbit.execute(channel -> {
                GetResponse raw = channel.basicGet(queue.getName(), false);
                MessageProperties props = new DefaultMessagePropertiesConverter()
                        .toMessageProperties(raw.getProps(), raw.getEnvelope(), "UTF-8");
                consumer.onMessage(new Message(raw.getBody(), props), channel);
                return null;
            });
        }
        JsonNode counts = success(cleanup()).path("counts");
        for (String type : new String[]{"jobs","executions","messages","attempts"}) {
            assertThat(counts.path(type).asInt()).isOne();
        }
    }

    @Test
    @DisplayName("批次登记校验权限和数量，同一运行编号只接受相同参数")
    void oneRegistrationPerRunAndNoOrdinaryJobCanJoin() throws Exception {
        http.perform(create(id, 2)).andExpect(status().isForbidden());
        http.perform(create(id, 501).header("X-Admin-Token", "batch-test")).andExpect(status().isBadRequest());
        JsonNode first = success(create(id, 2));
        assertThat(first.path("batchId").asString()).isEqualTo(id);
        assertThat(first.path("registered").asInt()).isEqualTo(2);
        assertThat(first.path("firstFireTime").asString()).endsWith("T00:00:00Z");
        assertThat(first.path("jobIds").size()).isEqualTo(2);
        assertThat(success(create(id, 2))).isEqualTo(first);
        http.perform(create(id, 3).header("X-Admin-Token", "batch-test")).andExpect(status().isConflict());
        for (JsonNode job : first.get("jobIds")) {
            assertThat(success(get("/jobs/" + job.asString())).path("enabled").asBoolean()).isTrue();
        }
    }
}
