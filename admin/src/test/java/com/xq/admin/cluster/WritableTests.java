package com.xq.admin.cluster;

import com.sun.net.httpserver.HttpServer;
import com.xq.admin.cluster.service.impl.ClusterServiceImpl;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 可写状态只依赖实例就绪探测，不读取数据库或 Docker 的容器状态。 */
class WritableTests {
    private final Compose compose = mock(Compose.class);
    private final ClusterData db = mock(ClusterData.class);
    private final ConcurrentLinkedQueue<String> paths = new ConcurrentLinkedQueue<>();
    private final AtomicInteger code = new AtomicInteger(200);
    private final AtomicReference<String> body = new AtomicReference<>("{\"nodeId\":\"a\"}");
    private HttpServer scheduler;
    private MockMvc http;

    @BeforeEach
    void start() throws Exception {
        scheduler = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        scheduler.createContext("/", exchange -> {
            paths.add(exchange.getRequestURI().toString());
            byte[] data = body.get().getBytes();
            exchange.sendResponseHeaders(code.get(), data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        scheduler.start();
        int port = scheduler.getAddress().getPort();
        when(compose.configured()).thenReturn(true);
        InstanceProbes probes = new InstanceProbes(new ObjectMapper(), List.of(port, port));
        http = MockMvcBuilders.standaloneSetup(new ClusterApi(new ClusterServiceImpl(compose, db, probes))).build();
    }

    @AfterEach
    void stop() {
        scheduler.stop(0);
        verifyNoInteractions(db);
        verify(compose, never()).states();
    }

    @Test
    @DisplayName("项目未配置时不探测本机端口")
    void unconfiguredProjectDoesNotContactLocalPorts() throws Exception {
        when(compose.configured()).thenReturn(false);
        expectWritable(false);
        assertThat(paths).isEmpty();
    }

    @Test
    @DisplayName("探测到首个就绪节点即停止，下次请求能发现全部节点离线")
    void stopsAtFirstReadyInstanceAndSeesSubsequentOutage() throws Exception {
        expectWritable(true);
        assertThat(paths).containsExactly("/ready");
        code.set(503);
        expectWritable(false);
        assertThat(paths).containsExactly("/ready", "/ready", "/ready");
    }

    @Test
    @DisplayName("无法连接实例时返回不可写")
    void disconnectedInstancesAreNotWritable() throws Exception {
        scheduler.stop(0);
        expectWritable(false);
    }

    @Test
    @DisplayName("就绪响应无效或缺少有效节点编号时返回不可写")
    void invalidReadinessResponsesFailClosed() throws Exception {
        for (String reply : List.of("", "bad json", "{}", "{\"nodeId\":42}", "{\"nodeId\":\" \"}")) {
            body.set(reply);
            expectWritable(false);
        }
    }

    private void expectWritable(boolean expected) throws Exception {
        http.perform(get("/api/cluster/writable"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.writable").value(expected))
                .andExpect(jsonPath("$.length()").value(1));
    }
}
