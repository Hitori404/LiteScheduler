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
