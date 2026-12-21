package com.xq.admin;

import org.springframework.web.bind.annotation.*;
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
}
