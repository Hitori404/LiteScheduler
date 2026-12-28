package com.xq.admin.cluster;

import com.xq.admin.cluster.Compose.Action;
import com.xq.admin.cluster.Compose.Instance;
import com.xq.admin.cluster.dto.InstanceActionDTO;
import com.xq.admin.cluster.enums.ClusterErrorCode;
import com.xq.admin.cluster.service.ClusterService;
import com.xq.admin.cluster.vo.Backlog;
import com.xq.admin.cluster.vo.Cluster;
import com.xq.admin.cluster.vo.Operation;
import com.xq.admin.common.exception.BusinessException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 绑定集群状态查询与受限实例操作，保留既有的响应结构。 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
class ClusterApi {
    private final ClusterService service;

    @GetMapping("/monitor/queue")
    Backlog queue() {
        return service.queue();
    }

    /** 当且仅当存在就绪的调度实例时允许提交。 */
    record WriteAvailability(boolean writable) {}

    @GetMapping("/cluster/writable")
    WriteAvailability writable() {
        return new WriteAvailability(service.isWritable());
    }

    @GetMapping("/cluster")
    Cluster cluster() {
        return service.cluster();
    }

    @PostMapping("/instances/{instance}/actions")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Operation submit(@PathVariable String instance, @Valid @RequestBody InstanceActionDTO body,
                     HttpServletRequest request) {
        Instance target = Instance.require(instance);
        Action action = Action.require(body.action());
        if (!request.getRequestURI().equals("/api/instances/" + target.service + "/actions")
                || request.getQueryString() != null || !body.isValidFor(action)) {
            throw new BusinessException(ClusterErrorCode.INVALID_REQUEST);
        }
        return service.submit(target, action, body.nodeId());
    }
}
