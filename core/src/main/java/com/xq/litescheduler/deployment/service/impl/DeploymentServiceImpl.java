package com.xq.litescheduler.deployment.service.impl;

import com.xq.litescheduler.deployment.mapper.DeploymentMapper;
import com.xq.litescheduler.deployment.service.DeploymentService;
import com.xq.litescheduler.deployment.vo.Readiness;
import com.xq.litescheduler.deployment.vo.RuntimeInfo;
import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;

/** 就绪判定按数据库、消费者、队列的顺序短路，避免无效声明。 */
@Service
@ConditionalOnProperty(name = "litescheduler.deployment.enabled", havingValue = "true")
public class DeploymentServiceImpl implements DeploymentService {
    private final DeploymentMapper mapper;
    private final ClusterLeases leases;
    private final AmqpAdmin admin;
    private final Queue queue;
    private final SimpleMessageListenerContainer consumer;
    private final int leaseSeconds;
    private final ExecutionTransaction executor;

    /** 使用调度器的租期秒数检查心跳，当前进程身份由租约和执行组件提供。 */
    public DeploymentServiceImpl(DeploymentMapper mapper, ClusterLeases leases, AmqpAdmin admin, Queue queue,
                                 SimpleMessageListenerContainer consumer,
                                 @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds,
                                 ExecutionTransaction executor) {
        this.mapper = mapper;
        this.leases = leases;
        this.admin = admin;
        this.queue = queue;
        this.consumer = consumer;
        this.leaseSeconds = leaseSeconds;
        this.executor = executor;
    }

    /** {@inheritDoc} */
    @Override
    public RuntimeInfo runtime() {
        Long ready = null;
        try {
            QueueInformation info = admin.getQueueInfo(queue.getName());
            if (info != null) {
                ready = info.getMessageCount();
            }
        } catch (AmqpException ignored) {
            // 共享队列缺测时仍能读取本地消费容器，不能把待消费数记为零。
        }
        String state = consumer.getActiveConsumerCount() > 0 ? "ACTIVE" : "INACTIVE";
        return new RuntimeInfo(leases.nodeId(), executor.executorId(), state, queue.getName(),
                ready, ready == null ? "未能获取共享队列状态" : null, Instant.now());
    }

    /** {@inheritDoc} */
    @Override
    public Optional<Readiness> readiness() {
        if (!mapper.isActive(leases.nodeId(), leaseSeconds) || consumer.getActiveConsumerCount() < 1
                || !queue.getName().equals(admin.declareQueue(queue))) {
            return Optional.empty();
        }
        return Optional.of(new Readiness(leases.nodeId(), queue.getName()));
    }
}
