package com.xq.litescheduler.controller;

import com.xq.litescheduler.execution.BusinessRetry;
import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.messaging.AttemptOutbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.OptionalInt;

/** 每条恢复记录独立提交，统一按分片、执行、尝试的顺序加锁。 */
@Component
public class RecoveryTransaction {

    private final JdbcClient jdbcClient;
    private final ClusterLeases leases;
    private final ExecutionTransaction executor;
    private final AttemptOutbox outbox;

    /** JDBC 更新执行，集群租约校验授权，执行事务记录超时结果，消息表接收新尝试。 */
    public RecoveryTransaction(JdbcClient jdbcClient, ClusterLeases leases, ExecutionTransaction executor,
                               AttemptOutbox outbox) {
        this.outbox = outbox;
        this.jdbcClient = jdbcClient;
        this.leases = leases;
        this.executor = executor;
    }

    /** 按分片授权 shard 和扫描快照 candidate 结束过期尝试。被占用或已变化时返回 false。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean Timeout(ShardLease shard, RecoveryCandidate candidate) {
        Optional<LockedExecution> current = LockExecution(shard, candidate);
        if (current.isEmpty() || !"RUNNING".equals(current.get().status())) {
            return false;
        }
        boolean unfinished = jdbcClient.sql("""
                SELECT finished_at IS NULL AND shard_id = ? FROM job_attempt
                WHERE execution_id = ? AND attempt_no = ? FOR UPDATE SKIP LOCKED
                """).params(shard.shardId(), candidate.executionId(), candidate.attemptNo())
                .query(Boolean.class).optional().orElse(false);
        return unfinished && executor.Timeout(candidate.executionId(), candidate.attemptNo());
    }

    /** 按分片授权 shard 和扫描快照 candidate 安排重试。取消、未到期或失去授权返回 false，插入失败回滚。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean Retry(ShardLease shard, RecoveryCandidate candidate) {
        Optional<LockedExecution> current = LockExecution(shard, candidate);
        if (current.isEmpty()) {
            return false;
        }
        OptionalInt next = BusinessRetry.NextAttempt(current.get().status(), candidate.attemptNo(),
                current.get().nextRetryTime());
        if (next.isEmpty()) {
            return false;
        }
        int updated = jdbcClient.sql("""
                UPDATE job_execution SET status = 'WAITING', current_attempt = ?, next_retry_time = NULL
                WHERE execution_id = ? AND next_retry_time <= UTC_TIMESTAMP(6)
                """).params(next.getAsInt(), candidate.executionId()).update();
        if (updated == 0) {
            return false;
        }
        outbox.Enqueue(candidate.executionId(), next.getAsInt());
        return true;
    }

    private record LockedExecution(String status, LocalDateTime nextRetryTime) {}

    /** 先核对分片任期，再独占仍指向扫描时尝试号的执行行，读取最新状态。 */
    private Optional<LockedExecution> LockExecution(ShardLease shard, RecoveryCandidate candidate) {
        if (!leases.LockValid(shard)) {
            return Optional.empty();
        }
        return jdbcClient.sql("""
                SELECT status, next_retry_time FROM job_execution
                WHERE execution_id = ? AND shard_id = ? AND current_attempt = ? FOR UPDATE SKIP LOCKED
                """).params(candidate.executionId(), shard.shardId(), candidate.attemptNo())
                .query(LockedExecution.class).optional();
    }
}
