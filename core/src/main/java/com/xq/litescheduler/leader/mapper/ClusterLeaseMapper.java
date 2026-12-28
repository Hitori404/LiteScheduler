package com.xq.litescheduler.leader.mapper;

import com.xq.litescheduler.leader.NodeCapacity;
import com.xq.litescheduler.leader.ShardLease;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Optional;

/** 按调用方的事务顺序读写选主和分片租约。所有有效期判断均使用数据库时钟。 */
@Mapper
public interface ClusterLeaseMapper {
    /** 记录节点心跳和正整数容量，不参与选主任期变更。 */
    void heartbeat(@Param("nodeId") String nodeId, @Param("capacity") int capacity);

    /** 独占选主行并返回加锁后的任期，缺少选主行时抛错。 */
    long lockTerm();

    /** 租约已过期时递增任期并授权指定节点，返回更新行数。 */
    int elect(@Param("nodeId") String nodeId, @Param("leaseSeconds") int leaseSeconds);

    /** 仅对本节点仍有效的原任期续租，返回更新行数。 */
    int renewLeader(@Param("nodeId") String nodeId, @Param("term") long term, @Param("leaseSeconds") int leaseSeconds);

    /** 按编号升序列出当前节点未交接且仍有效的授权。 */
    List<ShardLease> listOwned(@Param("nodeId") String nodeId);

    /** 仅按同一节点和分片任期延长未交接的有效授权，返回更新行数。 */
    int renewShard(@Param("shard") ShardLease shard, @Param("leaseSeconds") int leaseSeconds);

    /** 共享锁定分片并校验授权快照，行被占用或不存在时返回空。 */
    Optional<Boolean> lockShardForShare(@Param("shard") ShardLease shard);

    /** 已持有共享锁时，用新语句的数据库时间复核分片是否有效。 */
    boolean isShardValid(@Param("shardId") int shardId);

    /** 按节点编号列出心跳仍有效的节点和容量。 */
    List<NodeCapacity> listLiveNodes(@Param("leaseSeconds") int leaseSeconds);

    /** 独占选主行并比对持有者及任期，缺少选主行时返回空。 */
    Optional<Boolean> lockLeader(@Param("nodeId") String nodeId, @Param("term") long term);

    /** 取得分片锁后再次检验选主租约，防止使用等待前的数据库时间。 */
    boolean isLeaderValid();

    /** 无等待地独占分片，冲突或缺失时返回空。 */
    Optional<Integer> lockShard(@Param("shardId") int shardId);

    /** 按授权快照设置交接标志，不修改期限或持有者，返回更新行数。 */
    int handOver(@Param("shard") ShardLease shard);

    /** 在分片之后独占节点容量，冲突或缺失时返回空。 */
    Optional<String> lockCapacity(@Param("ownerId") String ownerId);

    /** 统计仍占用容量的全部有效租约，包括等待交接的分片。 */
    int countAssigned(@Param("ownerId") String ownerId);

    /** 以当前选主任期、心跳、容量和到期状态为条件授权，返回更新行数。 */
    int assign(@Param("ownerId") String ownerId, @Param("leaseSeconds") int leaseSeconds,
               @Param("shardId") int shardId, @Param("assigned") int assigned,
               @Param("nodeId") String nodeId, @Param("term") long term);

    /** 返回分配配额时使用的分片总数。 */
    int countShards();

    /** 返回当前有效且未交接的分片，按编号排序。 */
    List<ShardLease> listActive();

    /** 返回空闲或已到期的分片编号，按编号排序。 */
    List<Integer> listAvailable();
}
