package com.xq.admin;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@RestController
class SchedulerApi {
    private final SchedulerGateway gateway;

    SchedulerApi(SchedulerGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping(value = "/api/resources", consumes = "application/octet-stream")
    JsonNode upload(@RequestParam UUID requestId, @RequestParam String fileName, InputStream script) {
        return gateway.call("POST", "/resources?requestId=" + requestId
                + "&fileName=" + URLEncoder.encode(fileName, StandardCharsets.UTF_8), script);
    }

    @PostMapping("/api/executions/{id}/retry-now")
    JsonNode retry(@PathVariable long id, @RequestBody JsonNode request) {
        return gateway.call("POST", "/executions/" + id + "/retry-now", request);
    }

    @PostMapping("/api/scheduler/jobs")
    @ResponseStatus(HttpStatus.CREATED)
    JsonNode create(@RequestBody JsonNode request) {
        return gateway.call("POST", "/jobs", request);
    }

    @GetMapping("/api/scheduler/jobs")
    JsonNode jobs(@RequestParam(defaultValue = "20") int limit,
                  @RequestParam(required = false) Long afterJobId) {
        String cursor = afterJobId == null ? "" : "&afterJobId=" + afterJobId;
        return gateway.send("GET", "/jobs?limit=" + limit + cursor, null, false);
    }

    @GetMapping("/api/scheduler/jobs/{id}")
    JsonNode job(@PathVariable long id) {
        return gateway.send("GET", "/jobs/" + id, null, false);
    }

    @PutMapping("/api/scheduler/jobs/{id}")
    JsonNode update(@PathVariable long id, @RequestBody JsonNode request) {
        return gateway.call("PUT", "/jobs/" + id, request);
    }

    @PostMapping("/api/scheduler/jobs/{id}/{action:pause|resume}")
    JsonNode toggle(@PathVariable long id, @PathVariable String action, @RequestBody JsonNode request) {
        return gateway.call("POST", "/jobs/" + id + "/" + action, request);
    }

    @PostMapping("/api/scheduler/jobs/{id}/run-now")
    JsonNode runNow(@PathVariable long id, @RequestBody JsonNode request) {
        return gateway.call("POST", "/jobs/" + id + "/run-now", request);
    }

    @GetMapping("/api/scheduler/jobs/{id}/executions")
    JsonNode history(@PathVariable long id, @RequestParam(defaultValue = "20") int limit,
                     @RequestParam(required = false) Long beforeExecutionId) {
        String cursor = beforeExecutionId == null ? "" : "&beforeExecutionId=" + beforeExecutionId;
        return gateway.send("GET", "/jobs/" + id + "/executions?limit=" + limit + cursor, null, false);
    }

    @GetMapping("/api/scheduler/executions/{id}")
    JsonNode detail(@PathVariable long id) {
        return gateway.call("GET", "/executions/" + id, null);
    }

    @GetMapping("/api/executions/{id}/attempts/{attempt}/files/{file}")
    void file(@PathVariable long id, @PathVariable int attempt, @PathVariable UUID file,
              HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (id < 1 || attempt < 1 || request.getQueryString() != null) {
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.BAD_REQUEST, "下载参数无效");
        }
        gateway.download("/executions/" + id + "/attempts/" + attempt + "/files/" + file, response);
    }

    @PostMapping("/api/scheduler/executions/{id}/cancel")
    JsonNode cancel(@PathVariable long id) {
        return gateway.call("POST", "/executions/" + id + "/cancel", null);
    }
}
