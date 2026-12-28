package com.xq.admin.cluster.vo;

import java.util.List;

/** 单个预配置实例的状态。探测失败时保留未知值，allowedActions 仅包含安全动作。 */
public record Slot(String name, int port, String containerState, Boolean reachable, Boolean ready, String nodeId,
                String operation, String operationError, List<String> allowedActions) {}
