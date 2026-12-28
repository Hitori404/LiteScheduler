package com.xq.admin.cluster.vo;

import java.time.Instant;

/** 队列与数据库独立采样，缺测的计数保留空值。 */
public record Backlog(String queue, Long pending, Long claimed, Long readyMessages, Instant sampledAt,
                   boolean databaseAvailable, boolean queueAvailable) {}
