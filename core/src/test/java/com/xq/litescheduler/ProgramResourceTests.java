package com.xq.litescheduler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import com.xq.litescheduler.executor.JobExecution;
import com.xq.litescheduler.executor.ProgramResult;
import com.xq.litescheduler.executor.ProgramRunner;
import com.xq.litescheduler.program.ScriptUpload;
import com.xq.litescheduler.program.service.ProgramService;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用内存库、本地对象存储替身和临时通信通道验证脚本登记与取件。 */
@SpringBootTest(properties = {"litescheduler.dispatch.enabled=false", "litescheduler.console.enabled=true",
        "spring.datasource.url=jdbc:h2:mem:programs;MODE=MySQL", "spring.datasource.driver-class-name=org.h2.Driver",
        "console.token=program-test", "litescheduler.programs.access-key=test-key",
        "litescheduler.programs.secret-key=test-secret", "litescheduler.programs.bucket=test-programs",
        "litescheduler.programs.max-bytes=256"})
@AutoConfigureMockMvc
class ProgramResourceTests {
    private static HttpServer storage;
    private static final ExecutorService storageWorkers = Executors.newVirtualThreadPerTaskExecutor();
    private static final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private static final AtomicInteger puts = new AtomicInteger();
    private static volatile boolean losePutResponse;
    private static volatile boolean unavailable;
    private static volatile boolean corrupt;
    private static volatile boolean rejectWrites;
    private static volatile Runnable beforeMissingResponse;
    private final JdbcClient jdbc;
    private final MockMvc http;
    private final ProgramService programs;
    private final ObjectMapper json;

    @Autowired
    ProgramResourceTests(JdbcClient jdbc, MockMvc http, ProgramService programs, ObjectMapper json) {
        this.jdbc = jdbc;
        this.http = http;
        this.programs = programs;
        this.json = json;
    }

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry properties) throws IOException {
        storage = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        storage.setExecutor(storageWorkers);
        storage.createContext("/test-programs/", exchange -> {
            try (exchange) {
                Headers headers = exchange.getRequestHeaders();
                String path = exchange.getRequestURI().getPath();
                if (unavailable || rejectWrites && "PUT".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(503, -1);
                } else if (!headers.containsKey("Authorization")) {
                    exchange.sendResponseHeaders(403, -1);
                } else if ("PUT".equals(exchange.getRequestMethod())) {
                    puts.incrementAndGet();
                    byte[] bytes = exchange.getRequestBody().readAllBytes();
                    if (corrupt) {
                        bytes[0] ^= 1;
                    }
                    if (!"*".equals(headers.getFirst("If-None-Match"))) {
                        exchange.sendResponseHeaders(400, -1);
                    } else {
                        int code = objects.putIfAbsent(path, bytes) == null ? 200 : 412;
                        if (!losePutResponse) {
                            exchange.sendResponseHeaders(code, -1);
                        }
                    }
                } else if ("GET".equals(exchange.getRequestMethod()) && objects.containsKey(path)) {
                    byte[] bytes = objects.get(path);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } else {
                    beforeMissingResponse.run();
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        storage.start();
        properties.add("litescheduler.programs.endpoint", () -> "http://127.0.0.1:" + storage.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        storage.stop(0);
        storageWorkers.close();
    }

    @BeforeEach
    void prepare() {
        objects.clear();
        puts.set(0);
        losePutResponse = false;
        unavailable = false;
        corrupt = false;
        rejectWrites = false;
        beforeMissingResponse = () -> {};
        jdbc.sql("""
                DROP TABLE IF EXISTS program_resource;
                CREATE TABLE program_resource (
                    resource_id BIGINT AUTO_INCREMENT PRIMARY KEY, request_id VARCHAR UNIQUE,
                    file_name VARCHAR, entry_point VARCHAR, size_bytes BIGINT, sha256 VARCHAR,
                    bucket VARCHAR, object_key VARCHAR UNIQUE, status VARCHAR DEFAULT 'PREPARING',
                    failure_reason VARCHAR, verification_version BIGINT DEFAULT 0, created_at DATETIME);
                ALTER TABLE program_resource ALTER COLUMN resource_id RESTART WITH 9007199254740993
                """).update();
    }

    private MockHttpServletRequestBuilder upload(String name, String id, String text) {
        return post("/resources").param("fileName", name).param("requestId", id)
                .contentType("application/octet-stream").content(text);
    }

    @Test
    @DisplayName("取件校验脚本内容并区分临时故障与资源损坏")
    void executionFetchChecksTheRegisteredBytesAndDistinguishesTemporaryFailure() throws Exception {
        http.perform(upload("report.py", UUID.randomUUID().toString(), "print(41)")
                .header("X-Admin-Token", "program-test")).andExpect(status().isOk());
        long id = 9007199254740993L;
        Path local;
        try (ScriptUpload script = programs.fetch(id)) {
            local = script.path();
            assertThat(java.nio.file.Files.readString(local)).isEqualTo("print(41)");
        }
        assertThat(local).doesNotExist();
        unavailable = true;
        assertThatThrownBy(() -> programs.fetch(id)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("暂时");
        unavailable = false;
        objects.values().iterator().next()[0] ^= 1;
        assertThatThrownBy(() -> programs.fetch(id)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("校验");
        objects.clear();
        assertThatThrownBy(() -> programs.fetch(id)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("缺失");
        jdbc.sql("UPDATE program_resource SET entry_point='../report.py'").update();
        assertThatThrownBy(() -> programs.fetch(id)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("入口");
        jdbc.sql("UPDATE program_resource SET file_name='  .py',entry_point='  .py'").update();
        assertThatThrownBy(() -> programs.fetch(id)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("入口");
    }

    @Test
    @DisplayName("只有监督进程明确应答才可领取")
    @org.junit.jupiter.api.Timeout(20)
    void aListeningSocketIsNotReadyUntilTheSupervisorResponds(@TempDir Path temp) throws Exception {
        UnixDomainSocketAddress socket = UnixDomainSocketAddress.of(temp.resolve("probe.sock"));
        ProgramRunner runner = new ProgramRunner(programs, json, socket.getPath().toString());
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(socket);
            assertThat(runner.ready()).isFalse();
            server.accept().close();
            Future<Boolean> answer = storageWorkers.submit(runner::ready);
            try (SocketChannel connected = server.accept()) {
                assertThat(new DataInputStream(Channels.newInputStream(connected)).readLong()).isZero();
                Channels.newOutputStream(connected).write('R');
            }
            assertThat(answer.get(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    @DisplayName("仅发送校验通过的脚本及参数并在启动前复核租约")
    @org.junit.jupiter.api.Timeout(20)
    void sendOnlyVerifiedSourceAndArgumentsAndRecheckTheLeaseBeforeLaunch(@TempDir Path temp) throws Exception {
        http.perform(upload("report.py", UUID.randomUUID().toString(), "print(42)")
                .header("X-Admin-Token", "program-test")).andExpect(status().isOk());
        UnixDomainSocketAddress socket = UnixDomainSocketAddress.of(temp.resolve("runner.sock"));
        ProgramRunner runner = new ProgramRunner(programs, json, socket.getPath().toString());
        assertThat(runner.ready()).isFalse();
        JobExecution snapshot = new JobExecution(7, "日报", java.time.Instant.EPOCH, 9007199254740993L,
                "[\"中文 参数\", \"\"]");
        long until = System.currentTimeMillis() + 30_000;
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(socket);
            Future<ProgramResult> work = storageWorkers.submit(() -> runner.run(snapshot, () -> until, () -> until + 1));
            try (SocketChannel connected = server.accept()) {
                DataInputStream in = new DataInputStream(Channels.newInputStream(connected));
                assertThat(in.readLong()).isEqualTo(until);
                JsonNode meta = json.readTree(in.readNBytes(in.readInt()));
                assertThat(meta.size()).isEqualTo(3);
                assertThat(meta.get("arguments")).isEqualTo(json.readTree(snapshot.programArguments()));
                assertThat(meta.get("name").asString()).isEqualTo("report.py");
                assertThat(in.readNBytes(meta.get("size").asInt())).isEqualTo("print(42)".getBytes(StandardCharsets.UTF_8));
                OutputStream out = Channels.newOutputStream(connected);
                out.write('G');
                assertThat(in.readLong()).isEqualTo(until + 1);
                out.write("!{\"exitCode\":23,\"startedAt\":10,\"endedAt\":12}".getBytes(StandardCharsets.UTF_8));
            }
            assertThat(work.get(5, TimeUnit.SECONDS).exitCode()).isEqualTo(23);
        }
    }

    @Test
    @DisplayName("仅允许内部管理端上传且禁止读取脚本源码")
    void onlyAnAuthenticatedAdminCanSubmitAndCoreDoesNotServeSources() throws Exception {
        String id = UUID.randomUUID().toString();
        http.perform(upload("report.py", id, "pass")).andExpect(status().isForbidden());
        http.perform(upload("report.py", id, "pass").header("X-Admin-Token", "forged"))
                .andExpect(status().isForbidden());
        http.perform(post("/resources").contentType("application/octet-stream"))
                .andExpect(status().isForbidden());
        http.perform(get("/resources/1")).andExpect(status().isNotFound());
        http.perform(delete("/resources/1")).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("拒绝空脚本、危险文件名和非法请求编号")
    void rejectEmptyUnsafeOrUnsupportedScriptsAndMalformedRequestIds() throws Exception {
        String id = UUID.randomUUID().toString();
        for (String name : new String[]{"x.zip", "run.sh", ".py", "main.py.txt", "../report.py",
                "dir\\main.py", "bad\nname.py", "a".repeat(253) + ".py"}) {
            http.perform(upload(name, id, "pass").header("X-Admin-Token", "program-test"))
                    .andExpect(status().isBadRequest());
        }
        http.perform(upload("main.py", id, "").header("X-Admin-Token", "program-test"))
                .andExpect(status().isBadRequest());
        http.perform(upload("main.py", "bad", "pass").header("X-Admin-Token", "program-test"))
                .andExpect(status().isBadRequest());
        http.perform(upload("main.py", id, "#".repeat(257)).header("X-Admin-Token", "program-test"))
                .andExpect(status().is(413));
        assertThat(objects).isEmpty();
    }

    @Test
    @DisplayName("拒绝伪装成 Python 源文件的二进制内容")
    void rejectBinaryContentEvenWhenRenamedToPython() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("main.py"));
            zip.write("pass".getBytes(StandardCharsets.UTF_8));
        }
        for (byte[] data : new byte[][]{bytes.toByteArray(), new byte[]{'a', 0, 'b'}}) {
            http.perform(upload("renamed.py", UUID.randomUUID().toString(), "").content(data)
                            .header("X-Admin-Token", "program-test"))
                    .andExpect(status().isBadRequest());
        }
        assertThat(objects).isEmpty();
    }

    @Test
    @DisplayName("上传准备阶段不启动进程")
    void preparationStartsNoProcess(@TempDir Path temporary) throws Exception {
        Path events = temporary.resolve("upload.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("jdk.ProcessStart").withoutStackTrace();
            recording.start();
            http.perform(upload("report.py", UUID.randomUUID().toString(), "print('report')")
                            .header("X-Admin-Token", "program-test"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
            recording.stop();
            recording.dump(events);
        }
        assertThat(RecordingFile.readAllEvents(events).stream()
                .filter(event -> "jdk.ProcessStart".equals(event.getEventType().getName())).count()).isZero();
    }

    @Test
    @DisplayName("对象已确认缺失且修复失败时撤销就绪状态")
    void confirmedMissingObjectCannotRemainReadyAfterFailedRepair() throws Exception {
        String id = UUID.randomUUID().toString();
        http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        objects.clear();
        rejectWrites = true;
        http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("程序文件未保存，请检查私有存储"));
        rejectWrites = false;
        http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.resourceId").value("9007199254740993"));
    }

    @Test
    @DisplayName("迟到的缺失响应不得覆盖并发修复结果")
    void aDelayedMissingResponseCannotUndoAConcurrentRepair() throws Exception {
        String id = UUID.randomUUID().toString();
        CountDownLatch missing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger reads = new AtomicInteger();
        rejectWrites = true;
        beforeMissingResponse = () -> {
            if (reads.incrementAndGet() != 2) {
                return;
            }
            missing.countDown();
            try {
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ResultActions> first = pool.submit(() -> http.perform(upload("main.py", id, "pass")
                    .header("X-Admin-Token", "program-test")));
            try {
                assertThat(missing.await(10, TimeUnit.SECONDS)).isTrue();
                rejectWrites = false;
                http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
            } finally {
                release.countDown();
            }
            first.get(10, TimeUnit.SECONDS).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        }
    }

    @Test
    @DisplayName("临时存储故障可重试且不撤销已有校验成功状态")
    void failuresCanBeInspectedAndATransientReplayFailureCannotUndoVerifiedSuccess() throws Exception {
        String id = UUID.randomUUID().toString();
        unavailable = true;
        http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.resourceId").value("9007199254740993"))
                .andExpect(jsonPath("$.status").value("FAILED")).andExpect(jsonPath("$.failureReason").isNotEmpty());
        unavailable = false;
        http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.resourceId").value("9007199254740993"))
                .andExpect(jsonPath("$.status").value("READY")).andExpect(jsonPath("$.failureReason").doesNotExist());
        unavailable = true;
        http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"));
        assertThat(puts).hasValue(1);
    }

    @Test
    @DisplayName("摘要不符的对象不可使用且不能覆盖")
    void aChecksumMismatchIsNotUsableOrOverwrittenByReplay() throws Exception {
        String id = UUID.randomUUID().toString();
        corrupt = true;
        for (int i = 0; i < 2; i++) {
            http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("FAILED"))
                    .andExpect(jsonPath("$.failureReason").value("程序文件校验失败"));
        }
        assertThat(puts).hasValue(1);
    }

    @Test
    @DisplayName("并发重发同一请求只登记一个对象")
    void simultaneousReplaysWithOneRequestIdReturnOneResource() throws Exception {
        String id = UUID.randomUUID().toString();
        CyclicBarrier start = new CyclicBarrier(6);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> results = IntStream.range(0, 6).mapToObj(i -> pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"))
                        .andReturn().getResponse().getContentAsString();
            })).toList();
            String first = results.getFirst().get(20, TimeUnit.SECONDS);
            for (Future<String> result : results) {
                assertThat(result.get(20, TimeUnit.SECONDS)).isEqualTo(first);
            }
        }
        assertThat(objects).hasSize(1);
    }

    @Test
    @DisplayName("丢失响应后重发仍复用原登记且拒绝内容变化")
    void recoverLostPutAndRegistrationResponsesWithoutWritingAgainOrChangingContent() throws Exception {
        String id = UUID.randomUUID().toString();
        losePutResponse = true;
        for (int i = 0; i < 2; i++) {
            http.perform(upload("main.py", id, "pass").header("X-Admin-Token", "program-test"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("READY"))
                    .andExpect(jsonPath("$.resourceId").value("9007199254740993"));
        }
        http.perform(upload("main.py", id, "#new").header("X-Admin-Token", "program-test"))
                .andExpect(status().isConflict());
        http.perform(upload("other.py", id, "pass").header("X-Admin-Token", "program-test"))
                .andExpect(status().isConflict());
        assertThat(puts).hasValue(1);
        assertThat(objects).hasSize(1);
    }

    @Test
    @DisplayName("逐个核对脚本内容、长编号、大小边界和返回字段")
    void verifyStoredContentBeforeReturningAUniqueResourceForEachSubmission() throws Exception {
        String name = "日报.py";
        String boundary = "#".repeat(256);
        for (String id : new String[]{"9007199254740993", "9007199254740994"}) {
            http.perform(upload(name, UUID.randomUUID().toString(), boundary).header("X-Admin-Token", "program-test"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.resourceId").value(id))
                    .andExpect(jsonPath("$.fileName").value(name)).andExpect(jsonPath("$.entryPoint").value(name))
                    .andExpect(jsonPath("$.status").value("READY")).andExpect(jsonPath("$.sizeBytes").value(256))
                    .andExpect(jsonPath("$.objectKey").doesNotExist()).andExpect(jsonPath("$.bucket").doesNotExist());
        }
        assertThat(objects).hasSize(2);
        objects.forEach((key, bytes) -> {
            assertThat(key).doesNotContain(name);
            assertThat(bytes).isEqualTo(boundary.getBytes(StandardCharsets.UTF_8));
        });
    }
}
