package com.xq.litescheduler.controller;

import com.xq.litescheduler.execution.BusinessRetry;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/** 恢复控制器扫描本节点负责的执行，每条候选交给独立短事务处理。 */
@Component
public class RecoveryController {

    private static final Logger logger = LoggerFactory.getLogger(RecoveryController.class);
    private static final String activeShard = """
            AND EXISTS (SELECT 1 FROM scheduler_shard WHERE shard_id = ? AND owner_id = ?
                        AND epoch = ? AND NOT handing_over AND lease_until > UTC_TIMESTAMP(6))
            """;
    private final JdbcClient jdbcClient;
    private final ClusterLeases leases;
    private final RecoveryTransaction transaction;
    private final int batchSize;
    private final int waitingSeconds;

    /** 设置数据库、分片租约、恢复事务、批量上限及已发送消息的告警等待秒数。 */
    public RecoveryController(JdbcClient jdbcClient, ClusterLeases leases, RecoveryTransaction transaction,
                              @Value("${litescheduler.recovery.batch-size:100}") int batchSize,
                              @Value("${litescheduler.recovery.waiting-seconds:300}") int waitingSeconds) {
        if (batchSize < 1 || waitingSeconds < 1) {
            throw new IllegalArgumentException("恢复批量和告警等待秒数必须为正数");
        }
        this.waitingSeconds = waitingSeconds;
        this.jdbcClient = jdbcClient;
        this.leases = leases;
        this.transaction = transaction;
        this.batchSize = batchSize;
    }

    /** 固定本轮截止时间，分别扫描每个授权分片中超时和到期重试的执行。 */
    @Scheduled(fixedDelayString = "${litescheduler.recovery.fixed-delay-ms:1000}")
    public void Recover() {
        LocalDateTime deadline = jdbcClient.sql("SELECT UTC_TIMESTAMP(6)").query(LocalDateTime.class).single();
        // 超时与重试分别使用各自的索引和分页游标。
        for (ShardLease shard : leases.Owned()) {
            ProcessDue(shard, deadline, true);
            ProcessDue(shard, deadline, false);
        }
    }

    /** 按分片授权和本轮截止时间翻页，timeout 为真时处理执行超时，否则安排到期重试。 */
    private void ProcessDue(ShardLease shard, LocalDateTime deadline, boolean timeout) {
        RecoveryCandidate cursor = null;
        // 按读取时的截止时间和执行编号前进，即使某条被锁或写入失败也不会堵住下一页。
        while (true) {
            List<RecoveryCandidate> page;
            if (timeout) {
                page = Expired(shard, deadline, cursor);
            } else {
                page = Retries(shard, deadline, cursor);
            }
            // 每条记录独立提交，发生冲突后保留原执行，下一轮再核对。
            for (RecoveryCandidate candidate : page) {
                try {
                    if (timeout) {
                        transaction.Timeout(shard, candidate);
                    } else {
                        transaction.Retry(shard, candidate);
                    }
                } catch (RuntimeException exception) {
                    logger.error("恢复失败，分片={}，候选={}，处理超时={}", shard.shardId(), candidate, timeout, exception);
                }
            }
            if (page.size() < batchSize) {
                return;
            }
            cursor = page.getLast();
        }
    }

    /** 在给定分片和截止时间内，返回游标后仍在运行且租约过期的一页尝试。 */
    private List<RecoveryCandidate> Expired(ShardLease shard, LocalDateTime deadline, RecoveryCandidate cursor) {
        String sql = """
                SELECT a.execution_id, a.attempt_no, a.lease_until AS due_time
                FROM job_attempt a JOIN job_execution e
                  ON e.execution_id = a.execution_id AND e.current_attempt = a.attempt_no
                WHERE a.shard_id = ? AND a.finished_at IS NULL AND a.lease_until <= ?
                  AND e.shard_id = a.shard_id AND e.status = 'RUNNING'
                """ + activeShard;
        if (cursor != null) {
            sql += " AND (a.lease_until > ? OR (a.lease_until = ? AND a.execution_id > ?))";
        }
        JdbcClient.StatementSpec query = jdbcClient.sql(sql + " ORDER BY a.lease_until, a.execution_id LIMIT ?")
                .params(shard.shardId(), deadline, shard.shardId(), shard.ownerId(), shard.epoch());
        return ReadPage(query, cursor);
    }

    /** 在给定分片和截止时间内，返回游标后到期的一页重试。 */
    private List<RecoveryCandidate> Retries(ShardLease shard, LocalDateTime deadline, RecoveryCandidate cursor) {
        String sql = """
                SELECT execution_id, current_attempt AS attempt_no, next_retry_time AS due_time
                FROM job_execution WHERE shard_id = ? AND status = ?
                  AND next_retry_time <= ? AND current_attempt < ?
                """ + activeShard;
        if (cursor != null) {
            sql += " AND (next_retry_time > ? OR (next_retry_time = ? AND execution_id > ?))";
        }
        JdbcClient.StatementSpec query = jdbcClient.sql(sql + " ORDER BY next_retry_time, execution_id LIMIT ?")
                .params(shard.shardId(), BusinessRetry.waitingStatus, deadline, BusinessRetry.maxAttempts,
                        shard.shardId(), shard.ownerId(), shard.epoch());
        return ReadPage(query, cursor);
    }

    /** 为候选查询绑定上一页末尾的原时间、执行编号及页长，首页游标为空。 */
    private List<RecoveryCandidate> ReadPage(JdbcClient.StatementSpec query, RecoveryCandidate cursor) {
        if (cursor != null) {
            query.params(cursor.dueTime(), cursor.dueTime(), cursor.executionId());
        }
        return query.param(batchSize).query(RecoveryCandidate.class).list();
    }

    /** 定期报告缺消息和已发布后长期未被领取的执行，绝不推进 WAITING 的尝试号。 */
    @Scheduled(fixedDelayString = "${litescheduler.recovery.alert-delay-ms:30000}")
    public void CheckWaiting() {
        long lastId = jdbcClient.sql("SELECT COALESCE(MAX(execution_id), 0) FROM job_execution")
                .query(Long.class).single();
        // 固定本轮编号上界，持续新增的执行留到下轮检查。
        for (ShardLease shard : leases.Owned()) {
            ReportWaiting(shard, lastId);
        }
    }

    /** 按分片授权和编号上界检查异常，仍在发布或等待重发的消息交给分发器。 */
    private void ReportWaiting(ShardLease shard, long lastId) {
        long cursor = 0;
        // 排队告警不修改执行状态，必须按编号继续翻页才能发现后续异常。
        while (cursor < lastId) {
            List<WaitingIssue> issues = jdbcClient.sql("""
                    SELECT e.execution_id, e.current_attempt AS attempt_no, o.message_id
                    FROM job_execution e LEFT JOIN job_outbox o
                      ON o.execution_id = e.execution_id AND o.attempt_no = e.current_attempt
                    WHERE e.shard_id = ? AND e.status = 'WAITING' AND e.execution_id > ? AND e.execution_id <= ?
                      AND (o.message_id IS NULL OR
                           (o.status = 'SENT' AND o.sent_at <= UTC_TIMESTAMP(6) - INTERVAL ? SECOND))
                    """ + activeShard + " ORDER BY e.execution_id LIMIT ?")
                    .params(shard.shardId(), cursor, lastId, waitingSeconds, shard.shardId(),
                            shard.ownerId(), shard.epoch(), batchSize).query(WaitingIssue.class).list();
            // 每条告警保留可追查的执行、尝试和消息编号。
            for (WaitingIssue issue : issues) {
                if (issue.messageId() == null) {
                    logger.error("缺少待发消息，executionId={}，attemptNo={}", issue.executionId(), issue.attemptNo());
                } else {
                    logger.warn("长时间未领取，executionId={}，attemptNo={}，messageId={}",
                            issue.executionId(), issue.attemptNo(), issue.messageId());
                }
            }
            if (issues.size() < batchSize) {
                return;
            }
            cursor = issues.getLast().executionId();
        }
    }
}
