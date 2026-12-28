package com.xq.litescheduler.leader;

import com.xq.litescheduler.leader.mapper.ClusterLeaseMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.UUID;

/** 每次进程启动生成独立节点编号，所有租约都使用加锁后的 MySQL 时间。 */
@Component
public class ClusterLeases {

    private final String nodeId = UUID.randomUUID().toString();
    private final ClusterLeaseMapper mapper;
    private final int capacity;
    private final int leaseSeconds;

    /** 设置数据库、可同时承担的分片数和选主及分片租约秒数。 */
    public ClusterLeases(ClusterLeaseMapper mapper,
                         @Value("${litescheduler.cluster.capacity:16}") int capacity,
                         @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds) {
        if (capacity < 1 || leaseSeconds < 1) {
            throw new IllegalArgumentException("节点容量和租约秒数必须为正数");
        }
        this.mapper = mapper;
        this.capacity = capacity;
        this.leaseSeconds = leaseSeconds;
    }

    /** 返回当前进程的唯一编号，便于在数据库中核对心跳和归属。 */
    public String nodeId() {
        return nodeId;
    }

    /** 登记本节点的容量和当前心跳，不修改任期。 */
    public void heartbeat() {
        mapper.heartbeat(nodeId, capacity);
    }

    /** 仅在选主租约过期时开启新任期，其余时间只续签本节点传入的任期。未当选返回 0。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public long elect(long previousTerm) {
        long term = mapper.lockTerm();
        int elected = mapper.elect(nodeId, leaseSeconds);
        if (elected == 1) {
            return term + 1;
        }
        int renewed = mapper.renewLeader(nodeId, previousTerm, leaseSeconds);
        if (renewed == 1) {
            return term;
        }
        return 0;
    }

    /** 返回本进程仍有权接收新工作的分片快照。 */
    public List<ShardLease> owned() {
        return mapper.listOwned(nodeId);
    }

    /** 按快照续签未交接的有效分片。正在处理其他事务的分片留到下次心跳。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean renew(ShardLease shard) {
        if (!nodeId.equals(shard.ownerId()) || !lockExclusive(shard.shardId()) || !lockCapacity(nodeId)) {
            return false;
        }
        return mapper.renewShard(shard, leaseSeconds) == 1;
    }

    /** 调度和恢复事务先共享锁定分片，再按锁后的时钟验证快照。锁由外层事务释放。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean lockValid(ShardLease shard) {
        if (!nodeId.equals(shard.ownerId())) {
            return false;
        }
        boolean locked = mapper.lockShardForShare(shard).orElse(false);
        if (!locked) {
            return false;
        }
        return mapper.isShardValid(shard.shardId());
    }

    /** 返回心跳仍有效的节点及其容量，编号排序保证同一批节点得到稳定的配额。 */
    public List<NodeCapacity> liveNodes() {
        return mapper.listLiveNodes(leaseSeconds);
    }

    /** 锁定选主行再独占锁定分片，最后按数据库当前时间复核本进程的选主任期。 */
    private boolean lockAssignment(long term, int shardId) {
        boolean leader = mapper.lockLeader(nodeId, term).orElse(false);
        if (!leader || !lockExclusive(shardId)) {
            return false;
        }
        return mapper.isLeaderValid();
    }

    /** 尝试独占指定分片，避免等待在途调度或恢复事务而耽误其他分片。 */
    private boolean lockExclusive(int shardId) {
        return mapper.lockShard(shardId).isPresent();
    }

    /** 本任期只能将快照对应的有效分片标记为待交接，所有者与期限保持不变。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean handOver(long term, ShardLease shard) {
        if (!lockAssignment(term, shard.shardId())) {
            return false;
        }
        return mapper.handOver(shard) == 1;
    }

    /** 在分片锁之后锁定目标节点，避免并发续租未提交时低估其已占用的容量。 */
    private boolean lockCapacity(String ownerId) {
        return mapper.lockCapacity(ownerId).isPresent();
    }

    /** 当前任期将空闲或过期分片授权给仍有容量的存活节点，每次授权递增分片任期。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean assign(long term, int shardId, String ownerId) {
        if (!lockAssignment(term, shardId) || !lockCapacity(ownerId)) {
            return false;
        }
        int assigned = mapper.countAssigned(ownerId);
        return mapper.assign(ownerId, leaseSeconds, shardId, assigned, nodeId, term) == 1;
    }
}
