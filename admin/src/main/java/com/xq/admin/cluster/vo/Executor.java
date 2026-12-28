package com.xq.admin.cluster.vo;

import java.time.Instant;

/** 执行器活动，历史执行器的实例名和消费状态可以为空。 */
public record Executor(String instance, String executorId, String consumerState, Instant lastClaimedAt, Long running) {}
