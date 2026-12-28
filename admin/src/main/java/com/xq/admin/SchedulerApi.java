package com.xq.admin;

import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 仅转发白名单路由，保持调度节点的请求体、状态和响应结构。 */
@RequiredArgsConstructor
@RestController
class SchedulerApi {
    private final SchedulerGateway gateway;

    /** 转发用户观察到的尝试编号，管理凭据仅由服务端网关添加。 */
    @PostMapping("/api/executions/{id}/retry-now")
    JsonNode retry(@PathVariable long id, @RequestBody JsonNode request) {
        return gateway.call("POST", "/executions/" + id + "/retry-now", request);
    }

    /** 由调度节点校验并创建计划，成功时保留 201 状态。 */
    @PostMapping("/api/scheduler/jobs")
    @ResponseStatus(HttpStatus.CREATED)
    JsonNode create(@RequestBody JsonNode request) {
        return gateway.send("POST", "/jobs", request, false);
    }

    /** 返回指定编号之后的计划，首页省略 afterJobId。 */
    @GetMapping("/api/scheduler/jobs")
    JsonNode jobs(@RequestParam(defaultValue = "20") int limit,
                  @RequestParam(required = false) Long afterJobId) {
        String cursor = afterJobId == null ? "" : "&afterJobId=" + afterJobId;
        return gateway.send("GET", "/jobs?limit=" + limit + cursor, null, false);
    }

    /** 按计划编号读取调度端最新版本。 */
    @GetMapping("/api/scheduler/jobs/{id}")
    JsonNode job(@PathVariable long id) {
        return gateway.send("GET", "/jobs/" + id, null, false);
    }

    /** 原样转发版本和修改字段，由调度端核对并发冲突。 */
    @PutMapping("/api/scheduler/jobs/{id}")
    JsonNode update(@PathVariable long id, @RequestBody JsonNode request) {
        return gateway.send("PUT", "/jobs/" + id, request, false);
    }

    /** 仅允许暂停或恢复计划，保留调度端的状态冲突响应。 */
    @PostMapping("/api/scheduler/jobs/{id}/{action:pause|resume}")
    JsonNode toggle(@PathVariable long id, @PathVariable String action, @RequestBody JsonNode request) {
        return gateway.send("POST", "/jobs/" + id + "/" + action, request, false);
    }

    /** 使用上页末尾的执行编号续查，与本地只读接口共享游标语义。 */
    @GetMapping("/api/scheduler/jobs/{id}/executions")
    JsonNode history(@PathVariable long id, @RequestParam(defaultValue = "20") int limit,
                     @RequestParam(required = false) Long beforeExecutionId) {
        String cursor = beforeExecutionId == null ? "" : "&beforeExecutionId=" + beforeExecutionId;
        return gateway.send("GET", "/jobs/" + id + "/executions?limit=" + limit + cursor, null, false);
    }

    /** 按执行编号查询调度端快照和尝试明细。 */
    @GetMapping("/api/scheduler/executions/{id}")
    JsonNode detail(@PathVariable long id) {
        return gateway.send("GET", "/executions/" + id, null, false);
    }

    /** 转发取消操作，由调度端锁定记录并判断是否仍可取消。 */
    @PostMapping("/api/scheduler/executions/{id}/cancel")
    JsonNode cancel(@PathVariable long id) {
        return gateway.send("POST", "/executions/" + id + "/cancel", null, false);
    }
}
