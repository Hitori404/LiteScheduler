package com.xq.litescheduler.api;

import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Map;

/** 仅为容器提供进程级就绪检查，返回当前节点编号供故障演练核对。 */
@RestController
@ConditionalOnProperty(name = "litescheduler.deployment.enabled", havingValue = "true")
public class DeploymentHealth {

    private final JdbcClient jdbcClient;
    private final ClusterLeases leases;
    private final AmqpAdmin admin;
    private final Queue queue;
    private final SimpleMessageListenerContainer consumer;
    private final int leaseSeconds;
    private final ExecutionTransaction executor;

    /** 从数据库核对租约和节点心跳，leaseSeconds 限制心跳有效秒数，队列管理器及消费容器检查连接。 */
    public DeploymentHealth(JdbcClient jdbcClient, ClusterLeases leases, AmqpAdmin admin, Queue queue,
                            SimpleMessageListenerContainer consumer,
                            @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds,
                            ExecutionTransaction executor) {
        this.executor = executor;
        this.jdbcClient = jdbcClient;
        this.leases = leases;
        this.admin = admin;
        this.queue = queue;
        this.consumer = consumer;
        this.leaseSeconds = leaseSeconds;
    }

    public record RuntimeInfo(String nodeId, String executorId, String consumerState, String queue,
                              Long readyMessages, String queueError, Instant sampledAt) {}

    @GetMapping("/runtime")
    public RuntimeInfo Runtime() {
        Long ready = null;
        try {
            var info = admin.getQueueInfo(queue.getName());
            if (info != null) ready = info.getMessageCount();
        } catch (org.springframework.amqp.AmqpException ignored) {
            // 本地消费容器和共享队列分开采样，不能把查询失败记为零。
        }
        String state = consumer.getActiveConsumerCount() > 0 ? "ACTIVE" : "INACTIVE";
        return new RuntimeInfo(leases.NodeId(), executor.ExecutorId(), state, queue.getName(),
                ready, ready == null ? "未能获取共享队列状态" : null, Instant.now());
    }

    /** 没有有效 Leader、心跳或消费连接时返回 503，同名队列声明不一致时检查也会失败。 */
    @GetMapping("/ready")
    public ResponseEntity<Map<String, String>> Ready() {
        boolean active = jdbcClient.sql("""
                SELECT EXISTS (SELECT 1 FROM scheduler_node n JOIN leader_lease l ON l.lease_id = 1
                               WHERE n.node_id = ? AND n.heartbeat_at > UTC_TIMESTAMP(6) - INTERVAL ? SECOND
                                 AND l.owner_id IS NOT NULL AND l.lease_until > UTC_TIMESTAMP(6))
                """).params(leases.NodeId(), leaseSeconds).query(Boolean.class).single();
        if (!active || consumer.getActiveConsumerCount() < 1 || !queue.getName().equals(admin.declareQueue(queue))) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        return ResponseEntity.ok(Map.of("nodeId", leases.NodeId(), "queue", queue.getName()));
    }
}
