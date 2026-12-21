package com.xq.admin;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class GatewayTests {
    private HttpServer scheduler;
    private MockMvc http;

    @BeforeEach
    void start() throws Exception {
        scheduler = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        scheduler.createContext("/ready", exchange -> {
            byte[] response = "{\"nodeId\":\"a\",\"queue\":\"demo\"}".getBytes();
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        scheduler.start();
        int port = scheduler.getAddress().getPort();
        var gateway = new SchedulerGateway(new ObjectMapper(), "test-token", List.of(port, port));
        http = MockMvcBuilders.standaloneSetup(new SchedulerApi(gateway))
                .setControllerAdvice(new AdminErrors()).build();
    }

    @AfterEach
    void stop() {
        scheduler.stop(0);
    }

    @Test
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
