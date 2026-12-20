package com.xq.litescheduler.leader;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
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
    private final JdbcClient jdbcClient;
    private final int capacity;
    private final int leaseSeconds;

    /** 设置数据库、可同时承担的分片数和选主及分片租约秒数。 */
    public ClusterLeases(JdbcClient jdbcClient,
                         @Value("${litescheduler.cluster.capacity:16}") int capacity,
                         @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds) {
        if (capacity < 1 || leaseSeconds < 1) {
            throw new IllegalArgumentException("节点容量和租约秒数必须为正数");
        }
        this.jdbcClient = jdbcClient;
        this.capacity = capacity;
        this.leaseSeconds = leaseSeconds;
    }

    /** 返回当前进程的唯一编号，便于在数据库中核对心跳和归属。 */
    public String NodeId() {
        return nodeId;
    }

    /** 登记本节点的容量和当前心跳，不修改任期。 */
    public void Heartbeat() {
        jdbcClient.sql("""
                INSERT INTO scheduler_node (node_id, heartbeat_at, capacity) VALUES (?, UTC_TIMESTAMP(6), ?)
                ON DUPLICATE KEY UPDATE heartbeat_at = UTC_TIMESTAMP(6), capacity = ?
                """).params(nodeId, capacity, capacity).update();
    }

    /** 仅在选主租约过期时开启新任期，其余时间只续签本节点传入的任期。未当选返回 0。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public long Elect(long previousTerm) {
        long term = jdbcClient.sql("SELECT term FROM leader_lease WHERE lease_id = 1 FOR UPDATE")
                .query(Long.class).single();
        int elected = jdbcClient.sql("""
                UPDATE leader_lease SET owner_id = ?, term = term + 1,
                                        lease_until = UTC_TIMESTAMP(6) + INTERVAL ? SECOND
                WHERE lease_id = 1 AND lease_until <= UTC_TIMESTAMP(6)
                """).params(nodeId, leaseSeconds).update();
        if (elected == 1) {
            return term + 1;
        }
        int renewed = jdbcClient.sql("""
                UPDATE leader_lease SET lease_until = UTC_TIMESTAMP(6) + INTERVAL ? SECOND
                WHERE lease_id = 1 AND owner_id = ? AND term = ? AND lease_until > UTC_TIMESTAMP(6)
                """).params(leaseSeconds, nodeId, previousTerm).update();
        if (renewed == 1) {
            return term;
        }
        return 0;
    }

    /** 返回本进程仍有权接收新工作的分片快照。 */
    public List<ShardLease> Owned() {
        return jdbcClient.sql("""
                SELECT shard_id, epoch, owner_id FROM scheduler_shard
                WHERE owner_id = ? AND NOT handing_over AND lease_until > UTC_TIMESTAMP(6) ORDER BY shard_id
                """).param(nodeId).query(ShardLease.class).list();
    }

    /** 按快照续签未交接的有效分片。正在处理其他事务的分片留到下次心跳。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean Renew(ShardLease shard) {
        if (!nodeId.equals(shard.ownerId()) || !LockExclusive(shard.shardId()) || !LockCapacity(nodeId)) {
            return false;
        }
        return jdbcClient.sql("""
                UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6) + INTERVAL ? SECOND
                WHERE shard_id = ? AND owner_id = ? AND epoch = ? AND NOT handing_over
                  AND lease_until > UTC_TIMESTAMP(6)
                """).params(leaseSeconds, shard.shardId(), nodeId, shard.epoch()).update() == 1;
    }

    /** 调度和恢复事务先共享锁定分片，再按锁后的时钟验证快照。锁由外层事务释放。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean LockValid(ShardLease shard) {
        if (!nodeId.equals(shard.ownerId())) {
            return false;
        }
        boolean locked = jdbcClient.sql("""
                SELECT owner_id = ? AND epoch = ? AND NOT handing_over
                FROM scheduler_shard WHERE shard_id = ? FOR SHARE SKIP LOCKED
                """).params(nodeId, shard.epoch(), shard.shardId()).query(Boolean.class).optional().orElse(false);
        if (!locked) {
            return false;
        }
        return jdbcClient.sql("""
                SELECT lease_until > UTC_TIMESTAMP(6) FROM scheduler_shard WHERE shard_id = ? FOR SHARE
                """).param(shard.shardId()).query(Boolean.class).single();
    }

    /** 返回心跳仍有效的节点及其容量，编号排序保证同一批节点得到稳定的配额。 */
    public List<NodeCapacity> LiveNodes() {
        return jdbcClient.sql("""
                SELECT node_id, capacity FROM scheduler_node
                WHERE heartbeat_at > UTC_TIMESTAMP(6) - INTERVAL ? SECOND ORDER BY node_id
                """).param(leaseSeconds).query(NodeCapacity.class).list();
    }

    /** 锁定选主行再独占锁定分片，最后按数据库当前时间复核本进程的选主任期。 */
    private boolean LockAssignment(long term, int shardId) {
        boolean leader = jdbcClient.sql("""
                SELECT owner_id = ? AND term = ? FROM leader_lease WHERE lease_id = 1 FOR UPDATE
                """).params(nodeId, term).query(Boolean.class).optional().orElse(false);
        if (!leader || !LockExclusive(shardId)) {
            return false;
        }
        return jdbcClient.sql("""
                SELECT lease_until > UTC_TIMESTAMP(6) FROM leader_lease WHERE lease_id = 1 FOR UPDATE
                """).query(Boolean.class).single();
    }

    /** 尝试独占指定分片，避免等待在途调度或恢复事务而耽误其他分片。 */
    private boolean LockExclusive(int shardId) {
        return jdbcClient.sql("SELECT shard_id FROM scheduler_shard WHERE shard_id = ? FOR UPDATE SKIP LOCKED")
                .param(shardId).query(Integer.class).optional().isPresent();
    }

    /** 本任期只能将快照对应的有效分片标记为待交接，所有者与期限保持不变。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean HandOver(long term, ShardLease shard) {
        if (!LockAssignment(term, shard.shardId())) {
            return false;
        }
        return jdbcClient.sql("""
                UPDATE scheduler_shard SET handing_over = TRUE
                WHERE shard_id = ? AND owner_id = ? AND epoch = ? AND NOT handing_over
                  AND lease_until > UTC_TIMESTAMP(6)
                """).params(shard.shardId(), shard.ownerId(), shard.epoch()).update() == 1;
    }

    /** 在分片锁之后锁定目标节点，避免并发续租未提交时低估其已占用的容量。 */
    private boolean LockCapacity(String ownerId) {
        return jdbcClient.sql("SELECT node_id FROM scheduler_node WHERE node_id = ? FOR UPDATE SKIP LOCKED")
                .param(ownerId).query(String.class).optional().isPresent();
    }

    /** 当前任期将空闲或过期分片授权给仍有容量的存活节点，每次授权递增分片任期。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean Assign(long term, int shardId, String ownerId) {
        if (!LockAssignment(term, shardId) || !LockCapacity(ownerId)) {
            return false;
        }
        int assigned = jdbcClient.sql("""
                SELECT COUNT(*) FROM scheduler_shard WHERE owner_id = ? AND lease_until > UTC_TIMESTAMP(6)
                """).param(ownerId).query(Integer.class).single();
        return jdbcClient.sql("""
                UPDATE scheduler_shard s JOIN scheduler_node n ON n.node_id = ?
                JOIN leader_lease l ON l.lease_id = 1
                SET s.owner_id = n.node_id, s.epoch = s.epoch + 1, s.handing_over = FALSE,
                    s.lease_until = UTC_TIMESTAMP(6) + INTERVAL ? SECOND
                WHERE s.shard_id = ? AND (s.owner_id IS NULL OR s.lease_until <= UTC_TIMESTAMP(6))
                  AND n.capacity > ? AND n.heartbeat_at > UTC_TIMESTAMP(6) - INTERVAL ? SECOND
                  AND l.owner_id = ? AND l.term = ? AND l.lease_until > UTC_TIMESTAMP(6)
                """).params(ownerId, leaseSeconds, shardId, assigned, leaseSeconds, nodeId, term).update() == 1;
    }
}
