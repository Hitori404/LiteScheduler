package com.xq.admin.benchmark;

import com.xq.admin.batch.ClusterBatch;
import org.junit.jupiter.api.DisplayName;
import org.springframework.context.ConfigurableApplicationContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.Socket;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.awaitility.Awaitility.await;

/** 使用临时目录、本地脚本和模拟批次验证 HTTP、SSE 与报告协议。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.datasource.url=jdbc:h2:mem:benchmarks")
class BenchmarkTests {
    @TempDir static Path state;
    @LocalServerPort int port;
    @MockitoBean ClusterBatch batch;
    final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("console.benchmark-script", () -> state.resolve("controlled.py").toString());
        registry.add("console.state", () -> state.toString());
    }

    // HTTP/1.0 以关闭连接标记正文结尾，使用随机端口时也能验证线上 Host 过滤器。
    String http(String method, String path, String body, int status) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(8000);
            String headers = method + " /api/" + path + " HTTP/1.0\r\nHost: localhost:8090\r\n"
                    + "Content-Type: application/json\r\nContent-Length: " + body.getBytes(UTF_8).length + "\r\n\r\n";
            socket.getOutputStream().write((headers + body).getBytes(UTF_8));
            String response = new String(socket.getInputStream().readAllBytes(), UTF_8);
            assertThat(response.split("\r\n")[0]).contains(" " + status + " ");
            return response.split("\r\n\r\n", 2)[1];
        }
    }

    @Test
    @DisplayName("启动前拒绝超出范围或未声明的实验参数")
    void rejectsUnboundedOrForeignArgumentsBeforeLaunching() throws Exception {
        String isolated = """
                {"mode":"isolated","count":1,"seconds":2,"rounds":1,"intervals":[100],"timeout":5}
                """;
        for (String invalid : new String[]{
                isolated.replace("[100]", "[100,100]"), isolated.replace("[100]", "[\"100\"]"),
                isolated.replace("5}", "3}"), isolated.replace("[100]", "[]"),
                isolated.replace("[100]", "[0]"), isolated.replace("[100]", "[\"--port\"]"),
                isolated.replace("5}", "5,\"output\":\"override\"}"), isolated.replace("2,", "2.1,"),
                "{\"mode\":\"cluster\",\"count\":501,\"cronExpression\":\"* * * * * *\"}",
                "{\"mode\":\"cluster\",\"count\":2,\"cronExpression\":\"0 0 0 31 2 *\"}"}) {
            http("POST", "benchmarks", invalid, 400);
        }
    }

    @Test
    @DisplayName("非法报告过滤参数和字符串计划数量保留原有错误状态及提示")
    void rejectsInvalidReportFilterAndNonIntegralCount() throws Exception {
        JsonNode filterError = json.readTree(http("GET", "reports?size=101", "", 400));
        assertThat(filterError.path("detail").asString()).isEqualTo("报告筛选或分页参数错误");
        String request = CLUSTER.replace(":2,", ":\"2\",");
        JsonNode scaleError = json.readTree(http("POST", "benchmarks", request, 400));
        assertThat(scaleError.path("detail").asString()).isEqualTo("压测规模参数须为 1 至 500 的整数");
        verify(batch, never()).start(anyString(), eq(2), anyString());
    }

    JsonNode get(String path) throws Exception {
        return json.readTree(http("GET", path, "", 200));
    }

    private static final String CLUSTER = """
            {"mode":"cluster","count":2,"cronExpression":"* * * * * *"}
            """;

    @ParameterizedTest
    @EnumSource(value = HttpStatus.class, names = {"CONFLICT", "BAD_GATEWAY"})
    @DisplayName("停止失败后等待重新采样和新的用户请求")
    void failedStopNeedsFreshSampleAndAnotherExplicitRequest(HttpStatus status) throws Exception {
        Map<String, Object> running = Map.of("registered", 2, "stopped", false);
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicInteger reads = new AtomicInteger();
        when(batch.start(anyString(), eq(2), anyString())).thenReturn(running);
        when(batch.sample(anyString())).thenAnswer(call -> {
            if (stopped.get()) {
                reads.incrementAndGet();
            }
            return running;
        });
        when(batch.stop(anyString())).thenAnswer(call -> {
            stopped.set(true);
            throw new ResponseStatusException(status, "停止请求异常");
        }).thenReturn(Map.of("stopped", true, "remaining", 0, "ok", true));
        String id = json.readTree(http("POST", "benchmarks", CLUSTER, 202)).path("runId").asString();
        String path = "benchmarks/" + id;
        await().until(() -> "RUNNING".equals(get(path).path("phase").asString()));
        http("POST", path + "/stop", "", 202);
        await().until(() -> stopped.get() && get(path).path("error").isString());
        assertThat(get(path).path("canStop").asBoolean()).isFalse();
        await().until(() -> reads.get() >= 1);
        await().until(() -> get(path).path("canStop").asBoolean());
        assertThat(get(path).path("error").asString()).contains("停止请求异常");
        verify(batch).stop(id);
        http("POST", path + "/stop", "", 202);
        await().until(() -> "COMPLETED".equals(get(path).path("phase").asString()));
        verify(batch, times(2)).stop(id);
    }

    @Test
    @DisplayName("登记响应超时只跟踪既有批次，不重复提交")
    void lateRegistrationAfterTimeoutRemainsTrackedWithoutResubmission() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        when(batch.start(anyString(), eq(2), anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.BAD_GATEWAY, "登记响应超时"));
        when(batch.sample(anyString())).thenAnswer(call -> {
            if (reads.incrementAndGet() <= 5) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "尚未登记此批次");
            }
            return Map.of("registered", 2, "stopped", false);
        });
        when(batch.stop(anyString())).thenReturn(Map.of("stopped", true, "remaining", 0, "ok", true));
        String id = json.readTree(http("POST", "benchmarks", CLUSTER, 202)).path("runId").asString();
        String path = "benchmarks/" + id;
        await().until(() -> reads.get() >= 5);
        JsonNode pending = get("benchmarks?mode=cluster");
        assertThat(pending.path("runId").asString()).isEqualTo(id);
        assertThat(pending.path("error").asString()).contains("登记响应超时", "待核对");
        assertThat(pending.path("canStop").asBoolean()).isFalse();
        await().until(() -> get(path).path("canStop").asBoolean());
        verify(batch).start(id, 2, "* * * * * *");
        verify(batch, never()).stop(anyString());
        http("POST", path + "/stop", "", 202);
        await().until(() -> "COMPLETED".equals(get(path).path("phase").asString()));
    }

    @Test
    @DisplayName("停止后持续跟踪至排空，通过事件流和持久化报告保留失败对账结果")
    void keepsTrackingUntilStoppedAndSettledThenPersistsTheFailedReconciliation() throws Exception {
        String body = """
                {"mode":"cluster","count":2,"cronExpression":"* * * * * *"}
                """;
        AtomicBoolean stopped = new AtomicBoolean();
        AtomicBoolean settled = new AtomicBoolean();
        Map<String, Object> running = Map.of("registered", 2, "stopped", false, "backlog", 3,
                "nodes", 1, "shardsByNode", Map.of("a", 16), "completedPerSecond", 0.5,
                "sampledAt", "2026-01-01T00:00:00Z");
        Map<String, Object> draining = Map.of("remaining", 1, "stopped", true);
        Map<String, Object> done = Map.of("remaining", 0, "stopped", true, "ok", false, "failed", 1,
                "cleanupAllowed", false, "backlog", 1, "nodes", 2,
                "shardsByNode", Map.of("a", 8, "b", 8), "completedPerSecond", 1.25,
                "sampledAt", "2026-01-01T00:00:10Z");
        when(batch.start(anyString(), eq(2), anyString())).thenReturn(running);
        when(batch.sample(anyString())).thenAnswer(call -> settled.get() ? done : stopped.get() ? draining : running);
        when(batch.stop(anyString())).thenAnswer(call -> { stopped.set(true); return draining; });
        JsonNode run = json.readTree(http("POST", "benchmarks", body, 202));
        String id = run.path("runId").asString();
        assertThat(run.path("batchId").asString()).isEqualTo(id);
        assertThat(run.path("parameters")).isEqualTo(json.readTree(body));
        String path = "benchmarks/" + id;
        await().until(() -> get(path).path("registered").asInt() == 2);
        http("POST", "benchmarks", body, 409);
        http("POST", path + "/stop", "", 202);
        http("POST", path + "/stop", "", 202);
        await().until(() -> get(path).path("phase").asString().equals("DRAINING"));
        assertThat(get(path).path("remaining").asInt()).isOne();
        http("DELETE", "batches/" + id + "/details", "", 409);
        settled.set(true);
        String events = http("GET", path + "/events", "", 200);
        assertThat(events).contains("data:", id, "COMPLETED");
        JsonNode report = get("reports/" + id);
        assertThat(report.path("ok").asBoolean()).isFalse();
        assertThat(report.path("peakBacklog").asInt()).isEqualTo(3);
        JsonNode samples = report.path("clusterSamples");
        assertThat(samples.size()).isGreaterThanOrEqualTo(2);
        assertThat(samples.get(0).path("shardsByNode").path("a").asInt()).isEqualTo(16);
        assertThat(samples.get(0).path("backlog").asInt()).isEqualTo(3);
        JsonNode last = samples.get(samples.size() - 1);
        assertThat(last.path("nodes").asInt()).isEqualTo(2);
        assertThat(last.path("shardsByNode").path("b").asInt()).isEqualTo(8);
        assertThat(last.path("completedPerSecond").asDouble()).isEqualTo(1.25);
        assertThat(last.path("sampledAt").asString()).isEqualTo("2026-01-01T00:00:10Z");
        assertThat(report.path("failed").asInt()).isOne();
        JsonNode page = get("reports?mode=cluster&ok=false");
        assertThat(page.path("total").asInt()).isOne();
        assertThat(page.path("page").asInt()).isOne();
        assertThat(page.path("size").asInt()).isEqualTo(20);
        assertThat(page.path("items").get(0).has("rounds")).isFalse();
        http("DELETE", "batches/" + id + "/details", "", 409);
        verify(batch, never()).clean(anyString(), anyString());
    }

    @Test
    @DisplayName("实时状态已恢复仍须核实落盘报告中的异常清单")
    void cleanupRequiresResolvedOccurrencesInTheSavedReportEvenWhenLiveDetailsAreNowClear() throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        Path folder = java.nio.file.Files.createDirectories(state.resolve("litescheduler-console/reports"));
        Path file = folder.resolve(id + ".json");
        String path = "batches/" + id + "/details";
        when(batch.sample(id)).thenReturn(Map.of("cleanupAllowed", true, "cleaned", false));
        when(batch.clean(id, id)).thenReturn(Map.of("cleaned", true));
        String report = """
                {"runId":"%1$s","batchId":"%1$s","reportId":"%1$s","mode":"cluster","phase":"COMPLETED",
                 "finishedAt":"2026-01-01T00:00:00Z","ok":false,"stopped":true,"remaining":0,"failed":1,
                 "missingCount":0,"missing":[],"duplicates":[],"unexpected":[]}
                """.formatted(id);
        try {
            for (String key : java.util.List.of("missing", "duplicates", "unexpected")) {
                java.nio.file.Files.writeString(file, report.replace("\"" + key + "\":[]",
                        "\"" + key + "\":[\"7@2026-01-01T00:00:00Z\"]"));
                http("DELETE", path, "", 409);
            }
            java.nio.file.Files.writeString(file, report);
            http("DELETE", path, "", 200);
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    @Test
    @DisplayName("隔离实验停止时等待脚本回收且只保留正式轮结果")
    void stopWaitsForScriptCleanupAndKeepsOnlyFormalResults() throws Exception {
        java.nio.file.Files.writeString(state.resolve("controlled.py"), """
                import os, sys, json
                assert '--no-build' in sys.argv and os.environ['LITE_IMAGE'] == 'litescheduler-console:console'
                assert sys.version_info >= (3, 9)
                assert 'CONSOLE_TOKEN' not in os.environ and 'SPRING_DATASOURCE_PASSWORD' not in os.environ
                for phase in ('WARMUP', 'RUNNING'):
                    print('EVENT ' + json.dumps(dict(phase=phase, round=1, nodes=1, interval=100, shape='burst',
                          due=1, scheduled=1, sent=1, completed=1, peakBacklog=1, ok=True, finalRound=True)), flush=True)
                sys.stdin.read(1)
                print('EVENT {"phase":"STOPPED"}')
                """);
        String body = """
                {"mode":"isolated","count":1,"seconds":2,"rounds":1,"intervals":[100],"timeout":5}
                """;
        JsonNode run = json.readTree(http("POST", "benchmarks", body, 202));
        String id = run.path("runId").asString();
        String path = "benchmarks/" + id;
        await().until(() -> "RUNNING".equals(get(path).path("phase").asString()));
        assertThat(run.path("parameters")).isEqualTo(json.readTree(body));
        assertThat(get("benchmarks?mode=isolated").path("runId").asString()).isEqualTo(id);
        http("POST", path + "/stop", "", 202);
        assertThat(http("GET", path + "/events", "", 200)).contains("STOPPED");
        JsonNode report = get("reports/" + id);
        assertThat(report.path("ok").asBoolean()).isFalse();
        assertThat(report.path("rounds").size()).isOne();
        http("DELETE", "batches/" + id + "/details", "", 409);
    }

    @Test
    @DisplayName("数据库离线重启后从检查点恢复活动批次")
    void resumesAnActiveClusterRunDespiteAnOfflineDatabase() throws Exception {
        String id = java.util.UUID.randomUUID().toString();
        Path home = java.nio.file.Files.createTempDirectory(state, "restart");
        Path project = java.nio.file.Files.createDirectories(home.resolve("litescheduler-console"));
        java.nio.file.Files.writeString(project.resolve("active.json"), """
                {"runId":"%s","batchId":"%s","mode":"cluster","phase":"RUNNING","canStop":true,
                 "startedAt":"2026-12-20T00:00:00Z","sequence":15,"registered":4,
                 "parameters":{"mode":"cluster","count":4,"cronExpression":"* * * * * *"}}
                """.formatted(id, id));
        try (ConfigurableApplicationContext restarted = new org.springframework.boot.builder.SpringApplicationBuilder(com.xq.admin.AdminApplication.class)
                .run("--server.port=0", "--console.state=" + home, "--console.project=litescheduler-console",
                        "--spring.datasource.url=jdbc:h2:mem:restart")) {
            port = Integer.parseInt(restarted.getEnvironment().getProperty("local.server.port"));
            JsonNode run = get("benchmarks?mode=cluster");
            assertThat(run.path("runId").asString()).isEqualTo(id);
            assertThat(run.path("registered").asInt()).isEqualTo(4);
            assertThat(run.path("sequence").asInt()).isGreaterThan(15);
        }
    }
}
