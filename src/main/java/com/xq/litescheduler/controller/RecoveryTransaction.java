package com.xq.litescheduler.controller;

import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.messaging.AttemptOutbox;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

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
        if (!LockExecution(shard, candidate, "RUNNING")) {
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
        if (!LockExecution(shard, candidate, "RETRY_WAIT")) {
            return false;
        }
        int updated = jdbcClient.sql("""
                UPDATE job_execution SET status = 'WAITING', current_attempt = current_attempt + 1,
                                         next_retry_time = NULL
                WHERE execution_id = ? AND shard_id = ? AND status = 'RETRY_WAIT'
                  AND current_attempt = ? AND current_attempt < ? AND next_retry_time <= UTC_TIMESTAMP(6)
                """).params(candidate.executionId(), shard.shardId(), candidate.attemptNo(),
                        ExecutionTransaction.maxAttempts).update();
        if (updated == 0) {
            return false;
        }
        outbox.Enqueue(candidate.executionId(), candidate.attemptNo() + 1);
        return true;
    }

    /** 先共享锁定分片，再独占执行行，核实扫描的执行、尝试号和目标状态。 */
    private boolean LockExecution(ShardLease shard, RecoveryCandidate candidate, String status) {
        if (!leases.LockValid(shard)) {
            return false;
        }
        return jdbcClient.sql("""
                SELECT shard_id = ? AND status = ? AND current_attempt = ?
                FROM job_execution WHERE execution_id = ? FOR UPDATE SKIP LOCKED
                """).params(shard.shardId(), status, candidate.attemptNo(), candidate.executionId())
                .query(Boolean.class).optional().orElse(false);
    }
}
