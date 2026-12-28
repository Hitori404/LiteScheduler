package com.xq.litescheduler.controller;

import com.xq.litescheduler.execution.BusinessRetry;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.common.TraceContext;
import com.xq.litescheduler.controller.mapper.RecoveryMapper;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/** 恢复控制器扫描本节点负责的执行，每条候选交给独立短事务处理。 */
@Slf4j
@Component
public class RecoveryController {

    private final RecoveryMapper mapper;
    private final ClusterLeases leases;
    private final RecoveryTransaction transaction;
    private final int batchSize;
    private final int waitingSeconds;

    /** 设置数据库、分片租约、恢复事务、批量上限及已发送消息的告警等待秒数。 */
    public RecoveryController(RecoveryMapper mapper, ClusterLeases leases, RecoveryTransaction transaction,
                              @Value("${litescheduler.recovery.batch-size:100}") int batchSize,
                              @Value("${litescheduler.recovery.waiting-seconds:300}") int waitingSeconds) {
        if (batchSize < 1 || waitingSeconds < 1) {
            throw new IllegalArgumentException("恢复批量和告警等待秒数必须为正数");
        }
        this.waitingSeconds = waitingSeconds;
        this.mapper = mapper;
        this.leases = leases;
        this.transaction = transaction;
        this.batchSize = batchSize;
    }

    /** 固定本轮截止时间，分别扫描每个授权分片中超时和到期重试的执行。 */
    @Scheduled(fixedDelayString = "${litescheduler.recovery.fixed-delay-ms:1000}")
    public void recover() {
        LocalDateTime deadline = mapper.deadline();
        // 超时与重试分别使用各自的索引和分页游标。
        for (ShardLease shard : leases.owned()) {
            processDue(shard, deadline, true);
            processDue(shard, deadline, false);
        }
    }

    /** 按分片授权和本轮截止时间翻页，timeout 为真时处理执行超时，否则安排到期重试。 */
    private void processDue(ShardLease shard, LocalDateTime deadline, boolean timeout) {
        RecoveryCandidate cursor = null;
        // 按读取时的截止时间和执行编号前进，即使某条被锁或写入失败也不会堵住下一页。
        while (true) {
            List<RecoveryCandidate> page;
            if (timeout) {
                page = mapper.expired(shard, deadline, cursor, batchSize);
            } else {
                page = mapper.retries(shard, deadline, cursor, batchSize, BusinessRetry.WAITING_STATUS,
                        BusinessRetry.MAX_ATTEMPTS);
            }
            // 每条记录独立提交，发生冲突后保留原执行，下一轮再核对。
            for (RecoveryCandidate candidate : page) {
                try (TraceContext scope = TraceContext.open()) {
                    MDC.put("executionId", Long.toString(candidate.executionId()));
                    if (timeout) {
                        transaction.timeout(shard, candidate);
                    } else {
                        transaction.retry(shard, candidate);
                    }
                } catch (RuntimeException exception) {
                    log.error("恢复失败，分片={}，候选={}，处理超时={}", shard.shardId(), candidate, timeout, exception);
                }
            }
            if (page.size() < batchSize) {
                return;
            }
            cursor = page.getLast();
        }
    }

    /** 定期报告缺消息和已发布后长期未被领取的执行，绝不推进 WAITING 的尝试号。 */
    @Scheduled(fixedDelayString = "${litescheduler.recovery.alert-delay-ms:30000}")
    public void checkWaiting() {
        long lastId = mapper.lastExecutionId();
        // 固定本轮编号上界，持续新增的执行留到下轮检查。
        for (ShardLease shard : leases.owned()) {
            reportWaiting(shard, lastId);
        }
    }

    /** 按分片授权和编号上界检查异常，仍在发布或等待重发的消息交给分发器。 */
    private void reportWaiting(ShardLease shard, long lastId) {
        long cursor = 0;
        // 排队告警不修改执行状态，必须按编号继续翻页才能发现后续异常。
        while (cursor < lastId) {
            List<WaitingIssue> issues = mapper.waiting(shard, cursor, lastId, waitingSeconds, batchSize);
            // 每条告警保留可追查的执行、尝试和消息编号。
            for (WaitingIssue issue : issues) {
                if (issue.messageId() == null) {
                    log.error("缺少待发消息，executionId={}，attemptNo={}", issue.executionId(), issue.attemptNo());
                } else {
                    log.warn("长时间未领取，executionId={}，attemptNo={}，messageId={}",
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
