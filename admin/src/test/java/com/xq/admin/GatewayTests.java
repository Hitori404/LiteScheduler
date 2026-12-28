package com.xq.admin;

import com.sun.net.httpserver.HttpServer;
import com.xq.admin.cluster.InstanceProbes;
import com.xq.admin.common.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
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
    @DisplayName("文件下载仅使用服务端凭据且不允许附加存储路径")
    void onlyTheGatewaySuppliesCredentialsAndFilePathsAreFixed() throws Exception {
        String path = "/executions/9007199254740993/attempts/2/files/113a6478-ff6c-47cc-aa7f-e15fc7b7a781";
        byte[] bytes = {0, -1, 42};
        scheduler.createContext(path, exchange -> {
            try (exchange) {
                if (!"test-token".equals(exchange.getRequestHeaders().getFirst("X-Admin-Token"))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                exchange.getResponseHeaders().add("Content-Disposition", "attachment; filename=report.csv");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        http.perform(get("/api" + path).header("X-Admin-Token", "untrusted"))
                .andExpect(status().isOk()).andExpect(content().bytes(bytes))
                .andExpect(header().string("Content-Disposition", "attachment; filename=report.csv"))
                .andExpect(header().doesNotExist("X-Admin-Token"));
        http.perform(get("/api" + path + "?key=other")).andExpect(status().isBadRequest());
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
    @DisplayName("脚本上传保持文件内容和请求编号，丢失响应后不自动重发")
    void uploadForwardsOnlyTheScriptAndServerCredentialAndDoesNotReplayLostResponse() throws Exception {
        String id = "36594e3e-f731-461b-bccc-e1a3b55c951a";
        String name = "日报 + 1&2.py";
        byte[] script = "print('你好')\n".getBytes(StandardCharsets.UTF_8);
        AtomicInteger received = new AtomicInteger();
        scheduler.createContext("/resources", exchange -> {
            try (exchange) {
                String query = exchange.getRequestURI().getRawQuery();
                if (!"test-token".equals(exchange.getRequestHeaders().getFirst("X-Admin-Token"))
                        || !"application/octet-stream".equals(exchange.getRequestHeaders().getFirst("Content-Type"))
                        || !query.contains("fileName=" + URLEncoder.encode(name, StandardCharsets.UTF_8))
                        || !query.contains("requestId=" + id)
                        || !Arrays.equals(script, exchange.getRequestBody().readAllBytes())) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                if (received.incrementAndGet() == 1) {
                    return;
                }
                byte[] data = "{\"resourceId\":\"9007199254740993\",\"status\":\"READY\"}".getBytes();
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        for (int attempt = 1; attempt <= 2; attempt++) {
            ResultActions result = http.perform(post("/api/resources").param("fileName", name).param("requestId", id)
                    .header("X-Admin-Token", "forged").contentType("application/octet-stream").content(script));
            if (attempt == 1) {
                result.andExpect(status().isBadGateway());
            } else {
                result.andExpect(status().isOk()).andExpect(jsonPath("$.resourceId").value("9007199254740993"))
                        .andExpect(header().doesNotExist("X-Admin-Token"));
            }
            assertThat(received).hasValue(attempt);
        }
    }

    @Test
    @DisplayName("计划写操作仅使用服务端凭据，立即执行保留请求编号")
    void programActionsUseOnlyTheServerCredentialAndKeepManualKeys() throws Exception {
        String body = "{\"requestId\":\"36594e3e-f731-461b-bccc-e1a3b55c951a\"}";
        scheduler.createContext("/", exchange -> {
            try (exchange) {
                if (!"test-token".equals(exchange.getRequestHeaders().getFirst("X-Admin-Token"))
                        || (exchange.getRequestURI().getPath().endsWith("run-now")
                        && !body.equals(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                byte[] data = "{\"executionId\":\"9007199254740993\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
            }
        });
        for (MockHttpServletRequestBuilder request : List.of(
                post("/api/scheduler/jobs"), put("/api/scheduler/jobs/7"), post("/api/scheduler/jobs/7/pause"),
                post("/api/scheduler/jobs/7/resume"), post("/api/scheduler/jobs/7/run-now"),
                post("/api/scheduler/executions/42/cancel"))) {
            http.perform(request.header("X-Admin-Token", "forged").contentType("application/json").content(body))
                    .andExpect(status().is2xxSuccessful()).andExpect(header().doesNotExist("X-Admin-Token"))
                    .andExpect(jsonPath("$.executionId").value("9007199254740993"));
        }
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
