package com.xq.admin.cluster;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

@Component
class ClusterData {
    record Node(String nodeId, Instant heartbeatAt, int capacity, boolean alive) {}
    record Leader(String ownerId, String term, Instant leaseUntil, boolean valid) {}
    record Shard(int shardId, String ownerId, String epoch, Instant leaseUntil, boolean handingOver, boolean valid) {}
    record Activity(String executorId, Instant lastClaimedAt, long running) {}
    record Outbox(long pending, long claimed) {}
    record Snapshot(Instant sampledAt, List<Node> nodes, Leader leader, List<Shard> shards, List<Activity> activity) {
        boolean alive(String id) {
            return nodes.stream().anyMatch(n -> n.alive && n.nodeId.equals(id));
        }
    }

    private final JdbcClient db;
    private final int lease;

    ClusterData(JdbcClient db, @Value("${litescheduler.cluster.lease-seconds:12}") int lease) {
        this.db = db;
        this.lease = lease;
    }

    @Transactional(readOnly = true)
    public Snapshot snapshot() {
        Instant now = db.sql("SELECT UTC_TIMESTAMP(6)").query((rs, row) -> utc(rs, 1)).single();
        var nodes = db.sql("SELECT node_id, heartbeat_at, capacity FROM scheduler_node ORDER BY heartbeat_at DESC")
                .query((rs, row) -> new Node(rs.getString(1), utc(rs, 2), rs.getInt(3),
                        utc(rs, 2).isAfter(now.minusSeconds(lease)))).list();
        var leader = db.sql("SELECT owner_id, term, lease_until FROM leader_lease WHERE lease_id=1")
                .query((rs, row) -> new Leader(rs.getString(1), rs.getString(2), utc(rs, 3),
                        rs.getString(1) != null && utc(rs, 3).isAfter(now))).single();
        var shards = db.sql("SELECT shard_id, owner_id, epoch, lease_until, handing_over FROM scheduler_shard ORDER BY shard_id")
                .query((rs, row) -> new Shard(rs.getInt(1), rs.getString(2), rs.getString(3),
                        utc(rs, 4), rs.getBoolean(5), rs.getString(2) != null && utc(rs, 4).isAfter(now))).list();
        var activity = db.sql("""
                SELECT executor_id, MAX(claimed_at), SUM(finished_at IS NULL AND lease_until > ?)
                FROM job_attempt GROUP BY executor_id ORDER BY MAX(claimed_at) DESC
                """).param(LocalDateTime.ofInstant(now, ZoneOffset.UTC))
                .query((rs, row) -> new Activity(rs.getString(1), utc(rs, 2), rs.getLong(3))).list();
        return new Snapshot(now, nodes, leader, shards, activity);
    }

    Outbox outbox() {
        return db.sql("""
                SELECT COUNT(IF(status='PENDING',1,NULL)), COUNT(IF(status='CLAIMED',1,NULL))
                FROM job_outbox
                """).query((rs, row) -> new Outbox(rs.getLong(1), rs.getLong(2))).single();
    }

    private static Instant utc(ResultSet rs, int column) throws SQLException {
        return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC);
    }
}
