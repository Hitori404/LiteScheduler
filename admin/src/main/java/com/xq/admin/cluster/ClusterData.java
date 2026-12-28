package com.xq.admin.cluster;

import com.xq.admin.cluster.mapper.ClusterMapper;
import com.xq.admin.cluster.mapper.ClusterMapper.LeaderRow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** 在一个只读事务内采集数据库快照，时间比较均使用同一个数据库时刻。 */
@Component
public class ClusterData {
    /** 节点最近心跳、容量和按租期判断的存活状态。 */
    public record Node(String nodeId, Instant heartbeatAt, int capacity, boolean alive) {}

    /** 当前选主结果。任期以字符串保留精度，未选主时持有者为空。 */
    public record Leader(String ownerId, String term, Instant leaseUntil, boolean valid) {}

    /** 分片任期和交接标志，持有者未分配时租约无效。 */
    public record Shard(int shardId, String ownerId, String epoch, Instant leaseUntil,
                        boolean handingOver, boolean valid) {}

    /** 执行器最后一次领取任务的时间和未过期的任务数。 */
    public record Activity(String executorId, Instant lastClaimedAt, long running) {}

    /** 待发送和已领取的消息数。 */
    public record Outbox(long pending, long claimed) {}

    /** 一次成功采样返回的节点、任期和执行器历史。 */
    public record Snapshot(Instant sampledAt, List<Node> nodes, Leader leader, List<Shard> shards,
                           List<Activity> activity) {
        /** 仅当该节点仍在本次采样的心跳窗口内才允许发起实例操作。 */
        public boolean alive(String id) {
            return nodes.stream().anyMatch(node -> node.alive && node.nodeId.equals(id));
        }
    }

    private final ClusterMapper mapper;
    private final int leaseSeconds;

    ClusterData(ClusterMapper mapper, @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds) {
        this.mapper = mapper;
        this.leaseSeconds = leaseSeconds;
    }

    /** 严格晚于采样点的租约才有效，主租约行缺失时让调用方按数据库不可用降级。 */
    @Transactional(readOnly = true)
    public Snapshot snapshot() {
        LocalDateTime now = mapper.sampleTime();
        LocalDateTime cutoff = now.minusSeconds(leaseSeconds);
        List<Node> nodes = mapper.listNodes().stream()
                .map(row -> new Node(row.nodeId(), utc(row.heartbeatAt()), row.capacity(),
                        row.heartbeatAt().isAfter(cutoff))).toList();
        LeaderRow current = mapper.getLeader();
        if (current == null) {
            throw new EmptyResultDataAccessException(1);
        }
        Leader leader = new Leader(current.ownerId(), current.term(), utc(current.leaseUntil()),
                current.ownerId() != null && current.leaseUntil().isAfter(now));
        List<Shard> shards = mapper.listShards().stream()
                .map(row -> new Shard(row.shardId(), row.ownerId(), row.epoch(), utc(row.leaseUntil()),
                        row.handingOver(), row.ownerId() != null && row.leaseUntil().isAfter(now))).toList();
        List<Activity> activity = mapper.listActivity(now).stream()
                .map(row -> new Activity(row.executorId(), utc(row.lastClaimedAt()), row.running())).toList();
        return new Snapshot(utc(now), nodes, leader, shards, activity);
    }

    /** 单独读取发件箱，不依赖集群租约采样。 */
    public Outbox outbox() {
        return mapper.countOutbox();
    }

    private static Instant utc(LocalDateTime time) {
        return time.toInstant(ZoneOffset.UTC);
    }
}
