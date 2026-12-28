package com.xq.admin;

import com.sun.net.httpserver.HttpServer;
import com.xq.admin.cluster.InstanceProbes;
import com.xq.admin.common.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 用本机临时 HTTP 服务验证网关的选点、请求转发和内部凭据隔离。 */
class GatewayTests {
    private HttpServer scheduler;
    private MockMvc http;
    private final ConcurrentLinkedQueue<Integer> readiness = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void start() throws Exception {
        scheduler = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        scheduler.createContext("/ready", exchange -> {
            byte[] response = "{\"nodeId\":\"a\",\"queue\":\"demo\"}".getBytes();
            Integer code = readiness.poll();
            exchange.sendResponseHeaders(code == null ? 200 : code, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        scheduler.start();
        int port = scheduler.getAddress().getPort();
        ObjectMapper json = new ObjectMapper();
        SchedulerGateway gateway = new SchedulerGateway(json, "test-token", new InstanceProbes(json, List.of(port, port)));
        http = MockMvcBuilders.standaloneSetup(new SchedulerApi(gateway))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @AfterEach
    void stop() {
        scheduler.stop(0);
    }

    @Test
    @DisplayName("历史查询保留游标，不开放内部路由或透传管理凭据")
    void readKeepsCursorAndDoesNotExposeInternalRoutesOrHeaders() throws Exception {
        scheduler.createContext("/jobs/7/executions", exchange -> {
            if (exchange.getRequestHeaders().containsKey("X-Admin-Token")
                    || !"limit=1&beforeExecutionId=101".equals(exchange.getRequestURI().getQuery())) {
                exchange.sendResponseHeaders(400, -1);
            } else {
                byte[] data = "[{\"executionId\":100}]".getBytes();
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
            exchange.close();
        });
        http.perform(get("/api/scheduler/jobs/7/executions?limit=1&beforeExecutionId=101"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].executionId").value(100));
        http.perform(get("/api/scheduler/ready")).andExpect(status().isNotFound());
        http.perform(post("/api/scheduler/executions/42/retry-now")).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("每次写请求重新检查就绪状态并跳过不可用实例")
    void writesSkipUnavailableCandidatesAndRecheckReadinessEveryTime() throws Exception {
        readiness.addAll(List.of(503, 200, 503, 503));
        AtomicInteger created = new AtomicInteger();
        scheduler.createContext("/jobs", exchange -> {
            created.incrementAndGet();
            byte[] data = "{\"jobId\":7}".getBytes();
            exchange.sendResponseHeaders(201, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        http.perform(post("/api/scheduler/jobs").contentType("application/json").content("{}"))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.jobId").value(7));
        http.perform(post("/api/scheduler/jobs").contentType("application/json").content("{}"))
                .andExpect(status().isServiceUnavailable());
        assertThat(readiness).isEmpty();
        assertThat(created).hasValue(1);
    }

    @Test
    @DisplayName("写请求发送后连接中断，网关不自动重发")
    void writesAreNeverReplayedAfterConnectionLoss() throws Exception {
        AtomicInteger created = new AtomicInteger();
        scheduler.createContext("/jobs", exchange -> {
            exchange.getRequestBody().readAllBytes();
            created.incrementAndGet();
            exchange.close();
        });
        http.perform(post("/api/scheduler/jobs").contentType("application/json").content("{}"))
                .andExpect(status().isBadGateway());
        assertThat(created).hasValue(1);
    }

    @Test
    @DisplayName("立即重试只使用服务端凭据，返回冲突原因且不泄露凭据")
    void retryKeepsInternalCredentialsAndConflictDetailOnOneHop() throws Exception {
        scheduler.createContext("/executions/42/retry-now", exchange -> {
            if (!"test-token".equals(exchange.getRequestHeaders().getFirst("X-Admin-Token"))
                    || !"POST".equals(exchange.getRequestMethod())
                    || !"{\"expectedAttempt\":1}".equals(new String(exchange.getRequestBody().readAllBytes()))) {
                exchange.sendResponseHeaders(400, -1);
            } else {
                byte[] detail = "{\"detail\":\"执行状态已变化\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(409, detail.length);
                exchange.getResponseBody().write(detail);
            }
            exchange.close();
        });
        http.perform(post("/api/executions/42/retry-now").contentType("application/json")
                        .header("X-Admin-Token", "forged").content("{\"expectedAttempt\":1}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail").value("执行状态已变化"))
                .andExpect(header().doesNotExist("X-Admin-Token"));
    }
}
