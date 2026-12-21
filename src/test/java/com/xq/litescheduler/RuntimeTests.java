package com.xq.litescheduler;

import com.xq.litescheduler.api.DeploymentHealth;
import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueInformation;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RuntimeTests {
    @Test
    void runtimeKeepsIdentityAndConsumerWhenQueueObservationFails() throws Exception {
        var broker = mock(AmqpAdmin.class);
        when(broker.getQueueInfo("shared")).thenReturn(new QueueInformation("shared", 7, 2), null);
        var consumer = mock(SimpleMessageListenerContainer.class);
        when(consumer.getActiveConsumerCount()).thenReturn(1);
        var cluster = new ClusterLeases(null, 16, 12);
        var executor = new ExecutionTransaction(null, 30, 300, 5);
        var http = MockMvcBuilders.standaloneSetup(new DeploymentHealth(null, cluster, broker,
                new Queue("shared"), consumer, 12, executor)).build();
        http.perform(get("/runtime")).andExpect(status().isOk())
                .andExpect(jsonPath("$.nodeId").value(cluster.NodeId()))
                .andExpect(jsonPath("$.executorId").value(executor.ExecutorId()))
                .andExpect(jsonPath("$.queue").value("shared"))
                .andExpect(jsonPath("$.readyMessages").value(7))
                .andExpect(jsonPath("$.sampledAt").exists());
        http.perform(get("/runtime")).andExpect(status().isOk())
                .andExpect(jsonPath("$.executorId").value(executor.ExecutorId()))
                .andExpect(jsonPath("$.consumerState").value("ACTIVE"))
                .andExpect(jsonPath("$.readyMessages").doesNotExist())
                .andExpect(jsonPath("$.queueError").isNotEmpty());
    }
}
