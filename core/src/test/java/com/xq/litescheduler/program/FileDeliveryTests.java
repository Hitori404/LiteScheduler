package com.xq.litescheduler.program;

import com.sun.net.httpserver.HttpServer;
import com.xq.litescheduler.api.AttemptOutput;
import com.xq.litescheduler.execution.service.AttemptOutputService;
import com.xq.litescheduler.program.mapper.DeliveryMapper;
import com.xq.litescheduler.program.mapper.DownloadMapper;
import com.xq.litescheduler.program.service.impl.DownloadServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用隔离 MySQL、临时卷和本地存储替身验证日志与产物交付。 */
@SpringBootTest(properties = {"litescheduler.dispatch.enabled=false", "litescheduler.background.enabled=false"})
@EnabledIfSystemProperty(named = "cluster.test.mysql", matches = "true")
@Transactional
class FileDeliveryTests {
    private final JdbcClient jdbc;
    private final DeliveryMapper delivery;
    private final DownloadMapper downloads;
    private final AttemptOutputService outputs;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    @Autowired
    FileDeliveryTests(JdbcClient jdbc, DeliveryMapper delivery, DownloadMapper downloads,
                      AttemptOutputService outputs, TransactionTemplate transactions, ObjectMapper json) {
        this.jdbc = jdbc;
        this.delivery = delivery;
        this.downloads = downloads;
        this.outputs = outputs;
        this.transactions = transactions;
        this.json = json;
    }

    @TempDir Path root;
    private final long id = 9007199254740993L;
    private final String volume = UUID.randomUUID().toString();
    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    private final AtomicInteger puts = new AtomicInteger();
    private volatile boolean offline;
    private HttpServer server;
    private ProgramStorage storage;
    private AttemptFiles registry;
    private FileDelivery worker;
    private MockMvc http;

    @BeforeEach
    void prepare() throws IOException {
        Files.writeString(root.resolve("volume"), volume);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String key = exchange.getRequestURI().getPath();
                if (offline) {
                    exchange.sendResponseHeaders(503, -1);
                } else if ("PUT".equals(exchange.getRequestMethod())) {
                    puts.incrementAndGet();
                    objects.putIfAbsent(key, exchange.getRequestBody().readAllBytes());
                    // 对象已写入，关闭连接以模拟上传响应丢失。
                } else if ("DELETE".equals(exchange.getRequestMethod())) {
                    objects.remove(key);
                    exchange.sendResponseHeaders(204, -1);
                } else if (objects.containsKey(key)) {
                    byte[] data = objects.get(key);
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                } else {
                    exchange.sendResponseHeaders(404, -1);
                }
            }
        });
        server.start();
        storage = new ProgramStorage(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "test", "test");
        registry = new AttemptFiles(delivery, transactions, json, root, 7, 30);
        worker = new FileDelivery(delivery, registry, storage);
        http = MockMvcBuilders.standaloneSetup(
                new AttemptDownload(new DownloadServiceImpl(downloads, storage), "test")).build();
    }

    @AfterEach
    void close() {
        storage.close();
        server.stop(0);
    }

    private Path staged(int attempt, String kind, String text) throws IOException {
        String token = UUID.randomUUID().toString();
        jdbc.sql("""
                INSERT INTO job_attempt(execution_id,attempt_no,shard_id,executor_id,delivery_token,claimed_at,
                   lease_until,max_run_until,finished_at,result,exit_code)
                VALUES(?,?,1,UUID(),?,UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP(),UTC_TIMESTAMP(),?,?)
                """).params(id, attempt, token, attempt == 1 ? "FAILED" : "SUCCESS", attempt == 1 ? 7 : 0).update();
        registry.reserve(id, attempt);
        Path dir = Files.createDirectory(root.resolve(token));
        Path file = Files.writeString(dir.resolve(UUID.randomUUID().toString()), text);
        String digest = HexFormat.of().formatHex(ScriptUpload.digest().digest(Files.readAllBytes(file)));
        Files.writeString(dir.resolve("manifest.json"), """
                {"files":[{"fileId":"%s","kind":"%s","fileName":"report.csv","sizeBytes":%d,
                "sha256":"%s","preview":null}],"reason":null}
                """.formatted(file.getFileName(), kind, Files.size(file), digest));
        return file;
    }

    private String path(int attempt, Path file) {
        return "/executions/" + id + "/attempts/" + attempt + "/files/" + file.getFileName();
    }

    @Test
    @DisplayName("迟到的首次尝试不覆盖成功结果且响应丢失不重复上传")
    void lateFirstAttemptDoesNotReplaceSuccessAndLostResponsesNeverDuplicatePuts() throws Exception {
        Path first = staged(1, "ARTIFACT", "第一份");
        Path next = staged(2, "ARTIFACT", "完成");
        Path marker = Files.createFile(first.resolveSibling("writing"));
        worker.collect();
        worker.deliver();
        assertThat(next).doesNotExist();
        assertThat(first).exists();
        Files.delete(marker);
        worker.collect();
        offline = true;
        worker.deliver();
        assertThat(first).exists();
        http.perform(get(path(1, first)).header("X-Admin-Token", "test")).andExpect(status().isConflict());
        offline = false;
        worker = new FileDelivery(delivery, registry, storage);
        worker.collect();
        worker.deliver();
        worker.deliver();
        assertThat(puts.get()).isEqualTo(2);
        List<AttemptOutput> attempts = outputs.listOutputs(id);
        assertThat(attempts.getFirst().files().getFirst().incomplete()).isTrue();
        assertThat(attempts.getLast().files().getFirst().incomplete()).isFalse();
        http.perform(get(path(1, first))).andExpect(status().isForbidden());
        http.perform(get(path(2, first)).header("X-Admin-Token", "test")).andExpect(status().isNotFound());
        http.perform(get(path(2, next) + "?key=other").header("X-Admin-Token", "test")).andExpect(status().isBadRequest());
        http.perform(get(path(1, first)).header("X-Admin-Token", "test")).andExpect(content().bytes("第一份".getBytes(StandardCharsets.UTF_8)));
        http.perform(get(path(2, next)).header("X-Admin-Token", "test")).andExpect(content().bytes("完成".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    @DisplayName("拒绝错误对象位置和损坏内容，过期清理保护源码")
    void aWrongLocationCannotReadOrDeleteSourceAndCorruptBytesAreNeverServed() throws Exception {
        Path file = staged(2, "ARTIFACT", "报表");
        worker.collect();
        worker.deliver();
        String source = "/lite-programs/scripts/keep.py";
        objects.put(source, new byte[]{1});
        objects.put("/lite-artifacts/attempts/" + file.getFileName(), new byte[]{2});
        http.perform(get(path(2, file)).header("X-Admin-Token", "test")).andExpect(status().isConflict());
        assertThat(statusOfFile()).isEqualTo("DAMAGED");
        jdbc.sql("""
                UPDATE attempt_file SET bucket='lite-programs',object_key='scripts/keep.py',status='READY'
                WHERE execution_id=?
                """).param(id).update();
        http.perform(get(path(2, file)).header("X-Admin-Token", "test")).andExpect(status().isConflict());
        jdbc.sql("UPDATE attempt_file SET expires_at=UTC_TIMESTAMP(6) WHERE execution_id=?").param(id).update();
        worker.expire();
        assertThat(objects).containsKey(source);
    }

    @Test
    @DisplayName("只有确认原卷缺失且远端无对象才标记丢失")
    void onlyTheMountedOriginalVolumeAndConfirmedAbsenceCanEstablishLoss() throws Exception {
        Path file = staged(2, "ARTIFACT", "保留程序结果");
        worker.collect();
        Files.delete(file);
        Files.writeString(root.resolve("volume"), UUID.randomUUID().toString());
        worker.deliver();
        assertThat(statusOfFile()).isEqualTo("PENDING");
        Files.writeString(root.resolve("volume"), volume);
        offline = true;
        worker.deliver();
        assertThat(statusOfFile()).isEqualTo("PENDING");
        offline = false;
        worker.deliver();
        assertThat(statusOfFile()).isEqualTo("LOST");
        assertThat(jdbc.sql("SELECT result FROM job_attempt WHERE execution_id=?").param(id)
                .query(String.class).single()).isEqualTo("SUCCESS");
        assertThat(puts.get()).isZero();
    }

    private String statusOfFile() {
        return outputs.listOutputs(id).getFirst().files().getFirst().status();
    }

    @Test
    @DisplayName("保留期从尝试结束起计算且恢复不能延长有效期")
    void expiryStartsAtFinishAndCannotBeExtendedByRecovery() throws Exception {
        Path log = staged(1, "STDOUT", "日志");
        Path report = staged(2, "ARTIFACT", "报表");
        worker.collect();
        assertThat(jdbc.sql("""
                SELECT TIMESTAMPDIFF(DAY,finished_at,expires_at) FROM job_attempt JOIN attempt_file
                USING (execution_id,attempt_no) WHERE execution_id=? ORDER BY attempt_no
                """).param(id).query(Integer.class).list()).containsExactly(7, 30);
        worker.deliver();
        jdbc.sql("UPDATE attempt_file SET expires_at=UTC_TIMESTAMP(6) WHERE file_id=?")
                .param(log.getFileName().toString()).update();
        http.perform(get(path(1, log)).header("X-Admin-Token", "test")).andExpect(status().isGone());
        http.perform(get(path(2, report)).header("X-Admin-Token", "test")).andExpect(status().isOk());
        offline = true;
        worker.expire();
        assertThat(statusOfFile()).isEqualTo("EXPIRED");
        offline = false;
        worker.expire();
        assertThat(objects).hasSize(1);
        Path pending = staged(3, "ARTIFACT", "临时");
        worker.collect();
        jdbc.sql("UPDATE attempt_file SET expires_at=UTC_TIMESTAMP(6) WHERE execution_id=?").param(id).update();
        worker.expire();
        worker.deliver();
        assertThat(pending).doesNotExist();
        assertThat(objects).isEmpty();
        assertThat(puts.get()).isEqualTo(2);
        assertThat(outputs.listOutputs(id)).hasSize(3);
    }
}
