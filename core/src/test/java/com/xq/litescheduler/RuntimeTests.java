package com.xq.litescheduler;

import com.xq.litescheduler.api.DeploymentHealth;
import com.xq.litescheduler.deployment.mapper.DeploymentMapper;
import com.xq.litescheduler.deployment.service.DeploymentService;
import com.xq.litescheduler.deployment.service.impl.DeploymentServiceImpl;
import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 以本地替身固定就绪探针的短路顺序及独立采样协议。 */
class RuntimeTests {
    @Test
    @DisplayName("心跳过期时返回 503 且不触发 AMQP 队列声明")
    void inactiveNodeCannotDeclareQueue() throws Exception {
        DeploymentMapper mapper = mock(DeploymentMapper.class);
        AmqpAdmin broker = mock(AmqpAdmin.class);
        SimpleMessageListenerContainer consumer = mock(SimpleMessageListenerContainer.class);
        DeploymentService service = new DeploymentServiceImpl(mapper, new ClusterLeases(null, 16, 12), broker,
                new Queue("shared"), consumer, 12, new ExecutionTransaction(null, 30, 300, 5));
        MockMvc http = MockMvcBuilders.standaloneSetup(new DeploymentHealth(service)).build();

        http.perform(get("/ready")).andExpect(status().isServiceUnavailable());
        verifyNoInteractions(broker, consumer);
    }

    @Test
    @DisplayName("队列缺测时仍显示节点和消费者状态")
    void runtimeKeepsIdentityAndConsumerWhenQueueObservationFails() throws Exception {
        AmqpAdmin broker = mock(AmqpAdmin.class);
        when(broker.getQueueInfo("shared")).thenReturn(new QueueInformation("shared", 7, 2)).thenReturn(null);
        SimpleMessageListenerContainer consumer = mock(SimpleMessageListenerContainer.class);
        when(consumer.getActiveConsumerCount()).thenReturn(1);
        ClusterLeases cluster = new ClusterLeases(null, 16, 12);
        ExecutionTransaction executor = new ExecutionTransaction(null, 30, 300, 5);
        DeploymentService service = new DeploymentServiceImpl(null, cluster, broker,
                new Queue("shared"), consumer, 12, executor);
        MockMvc http = MockMvcBuilders.standaloneSetup(new DeploymentHealth(service)).build();
        http.perform(get("/runtime")).andExpect(status().isOk())
                .andExpect(jsonPath("$.nodeId").value(cluster.nodeId()))
                .andExpect(jsonPath("$.executorId").value(executor.executorId()))
                .andExpect(jsonPath("$.queue").value("shared"))
                .andExpect(jsonPath("$.readyMessages").value(7))
                .andExpect(jsonPath("$.sampledAt").exists());
        http.perform(get("/runtime")).andExpect(status().isOk())
                .andExpect(jsonPath("$.executorId").value(executor.executorId()))
                .andExpect(jsonPath("$.consumerState").value("ACTIVE"))
                .andExpect(jsonPath("$.readyMessages").doesNotExist())
                .andExpect(jsonPath("$.queueError").isNotEmpty());
    }
}
