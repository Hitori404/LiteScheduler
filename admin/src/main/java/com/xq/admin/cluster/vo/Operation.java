package com.xq.admin.cluster.vo;

/** 已受理的实例名和操作进行状态，完成情况由后续采样确认。 */
public record Operation(String instance, String operation) {}
