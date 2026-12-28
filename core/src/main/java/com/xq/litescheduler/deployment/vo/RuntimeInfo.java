package com.xq.litescheduler.deployment.vo;

import java.time.Instant;

/**
 * 本节点身份与共享队列的一次采样。
 * @param nodeId 随进程启动重新生成的节点编号
 * @param executorId 本次启动的执行器编号
 * @param consumerState 本地消费者的 ACTIVE 或 INACTIVE 状态
 * @param queue 共享队列名
 * @param readyMessages 待消费消息数，缺测时为空
 * @param queueError 队列不可用的原因，正常时为空
 * @param sampledAt 采样时刻
 */
public record RuntimeInfo(String nodeId, String executorId, String consumerState, String queue,
                          Long readyMessages, String queueError, Instant sampledAt) {}
