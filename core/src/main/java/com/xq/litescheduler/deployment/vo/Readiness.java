package com.xq.litescheduler.deployment.vo;

/** 当前通过就绪检查的节点编号和已声明的队列名称。 */
public record Readiness(String nodeId, String queue) {}
