package com.xq.litescheduler.leader;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 将心跳、分片续签与 Leader 分配分开调度，慢业务不占用续租线程。 */
@Slf4j
@Component
public class ClusterCoordinator {

    private final ClusterLeases leases;
    private final ShardAllocator allocator;
    private volatile long term;

    /** 绑定本进程的租约和分配器。 */
    public ClusterCoordinator(ClusterLeases leases, ShardAllocator allocator) {
        this.leases = leases;
        this.allocator = allocator;
    }

    /** 定期登记心跳，竞争或延续选主任期。 */
    @Scheduled(scheduler = "leaseScheduler", fixedDelayString = "${litescheduler.cluster.interval-ms:2000}")
    public void heartbeat() {
        leases.heartbeat();
        long elected = leases.elect(term);
        if (elected != term) {
            log.info("节点 {} 选主任期从 {} 变为 {}，0 表示未当选", leases.nodeId(), term, elected);
            term = elected;
        }
    }

    /** 节点即使不是 Leader，也要独立续签自己的分片。 */
    @Scheduled(scheduler = "leaseScheduler", fixedDelayString = "${litescheduler.cluster.interval-ms:2000}")
    public void renewShards() {
        // 每次只续签读取时的任期，单条锁冲突不会阻塞其余分片。
        for (ShardLease shard : leases.owned()) {
            leases.renew(shard);
        }
    }

    /** 只有选举成功后才尝试分配，每个分片变更仍在数据库中重验任期。 */
    @Scheduled(fixedDelayString = "${litescheduler.cluster.interval-ms:2000}")
    public void distribute() {
        long current = term;
        if (current > 0) {
            allocator.balance(current);
        }
    }
}
