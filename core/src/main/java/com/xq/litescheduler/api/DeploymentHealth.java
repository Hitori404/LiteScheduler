package com.xq.litescheduler.api;

import com.xq.litescheduler.deployment.service.DeploymentService;
import com.xq.litescheduler.deployment.vo.Readiness;
import com.xq.litescheduler.deployment.vo.RuntimeInfo;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅在部署模式暴露容器探针，保持就绪失败时 503 空响应。 */
@RestController
@RequiredArgsConstructor
@ConditionalOnProperty(name = "litescheduler.deployment.enabled", havingValue = "true")
public class DeploymentHealth {
    private final DeploymentService service;

    /** 返回本节点可观测的运行状态，队列缺测时返回明确原因。 */
    @GetMapping("/runtime")
    public RuntimeInfo runtime() {
        return service.runtime();
    }

    /** 没有有效 Leader、心跳或消费连接时返回 503。 */
    @GetMapping("/ready")
    public ResponseEntity<Readiness> ready() {
        return service.readiness().map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build());
    }
}
