package com.xq.admin;

import org.springframework.web.bind.annotation.*;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;

@RestController
class SchedulerApi {
    private final SchedulerGateway gateway;

    SchedulerApi(SchedulerGateway gateway) {
        this.gateway = gateway;
    }

    @PostMapping("/api/executions/{id}/retry-now")
    JsonNode retry(@PathVariable long id, @RequestBody JsonNode request) {
        return gateway.call("POST", "/executions/" + id + "/retry-now", request);
    }

    @PostMapping("/api/scheduler/jobs")
    @ResponseStatus(HttpStatus.CREATED)
    JsonNode create(@RequestBody JsonNode request) {
        return gateway.send("POST", "/jobs", request, false);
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
        return gateway.send("PUT", "/jobs/" + id, request, false);
    }

    @PostMapping("/api/scheduler/jobs/{id}/{action:pause|resume}")
    JsonNode toggle(@PathVariable long id, @PathVariable String action, @RequestBody JsonNode request) {
        return gateway.send("POST", "/jobs/" + id + "/" + action, request, false);
    }

    @GetMapping("/api/scheduler/jobs/{id}/executions")
    JsonNode history(@PathVariable long id, @RequestParam(defaultValue = "20") int limit,
                     @RequestParam(required = false) Long beforeExecutionId) {
        String cursor = beforeExecutionId == null ? "" : "&beforeExecutionId=" + beforeExecutionId;
        return gateway.send("GET", "/jobs/" + id + "/executions?limit=" + limit + cursor, null, false);
    }

    @GetMapping("/api/scheduler/executions/{id}")
    JsonNode detail(@PathVariable long id) {
        return gateway.send("GET", "/executions/" + id, null, false);
    }

    @PostMapping("/api/scheduler/executions/{id}/cancel")
    JsonNode cancel(@PathVariable long id) {
        return gateway.send("POST", "/executions/" + id + "/cancel", null, false);
    }
}
