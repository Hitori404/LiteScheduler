package com.xq.litescheduler.controller;

import com.xq.litescheduler.execution.BusinessRetry;
import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.messaging.AttemptOutbox;
import com.xq.litescheduler.controller.mapper.RecoveryMapper;
import com.xq.litescheduler.controller.mapper.RecoveryMapper.LockedExecution;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.OptionalInt;

/** 每条恢复记录独立提交，统一按分片、执行、尝试的顺序加锁。 */
@Component
@RequiredArgsConstructor
public class RecoveryTransaction {

    private final RecoveryMapper mapper;
    private final ClusterLeases leases;
    private final ExecutionTransaction executor;
    private final AttemptOutbox outbox;

    /** 按分片授权 shard 和扫描快照 candidate 结束过期尝试。被占用或已变化时返回 false。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean timeout(ShardLease shard, RecoveryCandidate candidate) {
        Optional<LockedExecution> current = lockExecution(shard, candidate);
        if (current.isEmpty() || !"RUNNING".equals(current.get().status())) {
            return false;
        }
        boolean unfinished = mapper.lockUnfinished(shard, candidate).orElse(false);
        return unfinished && executor.timeout(candidate.executionId(), candidate.attemptNo());
    }

    /** 按分片授权 shard 和扫描快照 candidate 安排重试。取消、未到期或失去授权返回 false，插入失败回滚。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean retry(ShardLease shard, RecoveryCandidate candidate) {
        Optional<LockedExecution> current = lockExecution(shard, candidate);
        if (current.isEmpty()) {
            return false;
        }
        OptionalInt next = BusinessRetry.nextAttempt(current.get().status(), candidate.attemptNo(),
                current.get().nextRetryTime(), current.get().maxAttempts());
        if (next.isEmpty()) {
            return false;
        }
        int updated = mapper.advanceRetry(candidate.executionId(), next.getAsInt());
        if (updated == 0) {
            return false;
        }
        outbox.enqueue(candidate.executionId(), next.getAsInt());
        return true;
    }

    /** 先核对分片任期，再独占仍指向扫描时尝试号的执行行，读取最新状态。 */
    private Optional<LockedExecution> lockExecution(ShardLease shard, RecoveryCandidate candidate) {
        if (!leases.lockValid(shard)) {
            return Optional.empty();
        }
        return mapper.lockExecution(shard, candidate);
    }
}
