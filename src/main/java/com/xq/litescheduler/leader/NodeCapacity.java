package com.xq.litescheduler.leader;

/** 一个心跳有效的进程编号，以及它最多能同时持有的分片数。 */
public record NodeCapacity(String nodeId, int capacity) {
}
