package com.xq.litescheduler.controller;

import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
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

    /** 使用集群租约保护执行记录，用执行器相同的失败规则结束超时尝试。 */
    public RecoveryTransaction(JdbcClient jdbcClient, ClusterLeases leases, ExecutionTransaction executor) {
        this.jdbcClient = jdbcClient;
        this.leases = leases;
        this.executor = executor;
    }

    /** 仅结束本分片仍在运行且已过期的当前尝试。被占用或已变化时返回 false。 */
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

    /** 到期后推进尝试号并插入新消息。取消、过早、过期快照均返回 false，插入失败整笔回滚。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean Retry(ShardLease shard, RecoveryCandidate candidate) {
        if (!LockExecution(shard, candidate, "RETRY_WAIT")) {
            return false;
        }
        int updated = jdbcClient.sql("""
                UPDATE job_execution SET status = 'WAITING', current_attempt = current_attempt + 1,
                                         next_retry_time = NULL
                WHERE execution_id = ? AND shard_id = ? AND status = 'RETRY_WAIT'
                  AND current_attempt = ? AND current_attempt < 3 AND next_retry_time <= UTC_TIMESTAMP(6)
                """).params(candidate.executionId(), shard.shardId(), candidate.attemptNo()).update();
        if (updated == 0) {
            return false;
        }
        jdbcClient.sql("""
                INSERT INTO job_outbox (execution_id, attempt_no, status, created_at)
                VALUES (?, ?, 'PENDING', UTC_TIMESTAMP(6))
                """).params(candidate.executionId(), candidate.attemptNo() + 1).update();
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
