package com.xq.admin.cluster.mapper;

import com.xq.admin.cluster.ClusterData.Outbox;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/** 集群监控的只读投影。数据库 DATETIME 均由调用方按 UTC 转换，任期以字符串返回。 */
@Mapper
public interface ClusterMapper {
    /** 节点心跳和分片容量。 */
    record NodeRow(String nodeId, LocalDateTime heartbeatAt, int capacity) {}

    /** 选主任期与有效期，空持有者表示尚未选主。 */
    record LeaderRow(String ownerId, String term, LocalDateTime leaseUntil) {}

    /** 按分片编号返回的持有者和交接状态。 */
    record ShardRow(int shardId, String ownerId, String epoch, LocalDateTime leaseUntil, boolean handingOver) {}

    /** 执行器最近领取时间及仍在租期内的尝试数。 */
    record ActivityRow(String executorId, LocalDateTime lastClaimedAt, long running) {}

    /** 返回本轮统一的数据库采样时间，保留微秒。 */
    LocalDateTime sampleTime();

    /** 按心跳倒序返回所有节点，包括已离线实例。 */
    List<NodeRow> listNodes();

    /** 读取固定租约行，缺行表示初始化不完整。 */
    LeaderRow getLeader();

    /** 返回所有分片的租约。 */
    List<ShardRow> listShards();

    /** 按本次数据库时间统计执行器的有效尝试。 */
    List<ActivityRow> listActivity(@Param("now") LocalDateTime now);

    /** 即使消息队列不可用也能单独读取待发和已领取的计数。 */
    Outbox countOutbox();
}
