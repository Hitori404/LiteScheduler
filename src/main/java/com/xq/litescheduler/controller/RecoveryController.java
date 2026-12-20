package com.xq.litescheduler.controller;

import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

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

    /** 每轮只读取授权分片中到期的记录，数据库写入失败留给下轮处理。 */
    @Scheduled(fixedDelayString = "${litescheduler.recovery.fixed-delay-ms:1000}")
    public void Recover() {
        // 每个分片分别按截止时间查找过期租约，避免一个热点分片用尽本轮名额。
        for (ShardLease shard : leases.Owned()) {
            RecoverTimeouts(shard);
            ScheduleRetries(shard);
        }
    }

    /** 在给定分片内检查仍在运行的当前尝试。 */
    private void RecoverTimeouts(ShardLease shard) {
        List<RecoveryCandidate> expired = jdbcClient.sql("""
                SELECT a.execution_id, a.attempt_no FROM job_attempt a JOIN job_execution e
                  ON e.execution_id = a.execution_id AND e.current_attempt = a.attempt_no
                WHERE a.shard_id = ? AND a.finished_at IS NULL AND a.lease_until <= UTC_TIMESTAMP(6)
                  AND e.shard_id = a.shard_id AND e.status = 'RUNNING'
                """ + activeShard + " ORDER BY a.lease_until, a.execution_id LIMIT ?")
                .params(shard.shardId(), shard.shardId(), shard.ownerId(), shard.epoch(), batchSize)
                .query(RecoveryCandidate.class).list();
        // 单条异常不阻止其他执行恢复。
        for (RecoveryCandidate candidate : expired) {
            try {
                transaction.Timeout(shard, candidate);
            } catch (RuntimeException exception) {
                logger.error("处理执行超时失败，候选={}", candidate, exception);
            }
        }
    }

    /** 在给定分片内按允许重试的时间安排下一轮尝试。 */
    private void ScheduleRetries(ShardLease shard) {
        List<RecoveryCandidate> retries = jdbcClient.sql("""
                SELECT execution_id, current_attempt AS attempt_no FROM job_execution
                WHERE shard_id = ? AND status = 'RETRY_WAIT' AND next_retry_time <= UTC_TIMESTAMP(6)
                  AND current_attempt < 3
                """ + activeShard + " ORDER BY next_retry_time, execution_id LIMIT ?")
                .params(shard.shardId(), shard.shardId(), shard.ownerId(), shard.epoch(), batchSize)
                .query(RecoveryCandidate.class).list();
        // 各条重试分别提交，唯一键冲突只回滚对应执行。
        for (RecoveryCandidate candidate : retries) {
            try {
                transaction.Retry(shard, candidate);
            } catch (RuntimeException exception) {
                logger.error("创建重试消息失败，候选={}", candidate, exception);
            }
        }
    }

    /** 定期报告缺消息和已发布后长期未被领取的执行，绝不推进 WAITING 的尝试号。 */
    @Scheduled(fixedDelayString = "${litescheduler.recovery.alert-delay-ms:30000}")
    public void CheckWaiting() {
        // 只检查有授权的分片。仍在发布或等待重发的消息交由分发器处理。
        for (ShardLease shard : leases.Owned()) {
            List<WaitingIssue> issues = jdbcClient.sql("""
                    SELECT e.execution_id, e.current_attempt AS attempt_no, o.message_id
                    FROM job_execution e LEFT JOIN job_outbox o
                      ON o.execution_id = e.execution_id AND o.attempt_no = e.current_attempt
                    WHERE e.shard_id = ? AND e.status = 'WAITING'
                      AND (o.message_id IS NULL OR
                           (o.status = 'SENT' AND o.sent_at <= UTC_TIMESTAMP(6) - INTERVAL ? SECOND))
                    """ + activeShard + " ORDER BY e.execution_id LIMIT ?")
                    .params(shard.shardId(), waitingSeconds, shard.shardId(), shard.ownerId(), shard.epoch(), batchSize)
                    .query(WaitingIssue.class).list();
            // 保留可追查的执行、尝试和消息编号。
            for (WaitingIssue issue : issues) {
                if (issue.messageId() == null) {
                    logger.error("缺少待发消息，executionId={}，attemptNo={}", issue.executionId(), issue.attemptNo());
                } else {
                    logger.warn("长时间未领取，executionId={}，attemptNo={}，messageId={}",
                            issue.executionId(), issue.attemptNo(), issue.messageId());
                }
            }
        }
    }
}
