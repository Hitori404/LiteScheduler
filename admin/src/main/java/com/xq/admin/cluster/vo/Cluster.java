package com.xq.admin.cluster.vo;

import com.xq.admin.cluster.ClusterData.Leader;
import com.xq.admin.cluster.ClusterData.Node;
import com.xq.admin.cluster.ClusterData.Shard;

import java.time.Instant;
import java.util.List;

/** 同一轮采样的集群状态，数据库或容器服务不可用时标记缺少的数据来源。 */
public record Cluster(Instant sampledAt, boolean writable, boolean dockerAvailable, boolean databaseAvailable,
                   List<Slot> instances, List<Node> nodes, Leader leader, List<Shard> shards, List<Executor> executors) {}
