package com.xq.litescheduler.leader;

import com.xq.litescheduler.leader.mapper.ClusterLeaseMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Leader 先按容量平分目标数量，保留现有授权，只交接超过目标的部分。 */
@Component
@RequiredArgsConstructor
public class ShardAllocator {

    private final ClusterLeases leases;
    private final ClusterLeaseMapper mapper;

    /** 根据已当选的任期规划一轮分配，分片锁被占用或授权失效时下一轮重查。 */
    public void balance(long term) {
        Map<String, Integer> remaining = quotas(leases.liveNodes());
        if (remaining.isEmpty()) {
            return;
        }
        List<ShardLease> active = mapper.listActive();
        // 只交接心跳正常且超额的节点。心跳中断的分片仍需等待原授权到期。
        for (ShardLease shard : active) {
            Integer slots = remaining.get(shard.ownerId());
            if (slots == null) {
                continue;
            }
            if (slots > 0) {
                remaining.put(shard.ownerId(), slots - 1);
            } else {
                leases.handOver(term, shard);
            }
        }
        List<Integer> available = mapper.listAvailable();
        // 给仍有空位的节点补足缺口，分配失败不扣减名额。
        for (int shardId : available) {
            // 按稳定的进程顺序找接收者，每个分片最多提交一次成功的授权。
            for (Map.Entry<String, Integer> node : remaining.entrySet()) {
                if (node.getValue() > 0 && leases.assign(term, shardId, node.getKey())) {
                    node.setValue(node.getValue() - 1);
                    break;
                }
            }
        }
    }

    /** 在存活节点间轮流分配名额，返回每个节点不超过自身容量的目标数量。 */
    private Map<String, Integer> quotas(List<NodeCapacity> nodes) {
        int count = mapper.countShards();
        Map<String, Integer> targets = new LinkedHashMap<>();
        // 存活但没有名额的节点仍须交出旧分片，缺少心跳的节点才从分配表中省略。
        for (NodeCapacity node : nodes) {
            targets.put(node.nodeId(), 0);
        }
        // 每轮给未满的节点各增加一个名额，全部满载后保留剩余空闲分片。
        while (count > 0) {
            int before = count;
            // 编号较小的节点优先得到不能平分的余数。
            for (NodeCapacity node : nodes) {
                int current = targets.get(node.nodeId());
                if (current < node.capacity() && count > 0) {
                    targets.put(node.nodeId(), current + 1);
                    count--;
                }
            }
            if (count == before) {
                break;
            }
        }
        return targets;
    }
}
