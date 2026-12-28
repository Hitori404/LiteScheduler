package com.xq.litescheduler.controller.mapper;

import com.xq.litescheduler.controller.RecoveryCandidate;
import com.xq.litescheduler.controller.WaitingIssue;
import com.xq.litescheduler.leader.ShardLease;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 恢复扫描与写回共用的数据库操作。扫描得到的候选不能替代锁内复核。 */
@Mapper
public interface RecoveryMapper {
    /** 执行行被独占时的状态与允许重试时间，非等待重试状态时间可为空。 */
    record LockedExecution(String status, LocalDateTime nextRetryTime) {}

    /** 固定单轮扫描的数据库 UTC 截止时间。 */
    LocalDateTime deadline();

    /** 固定告警检查的执行编号上界，空表返回零。 */
    long lastExecutionId();

    /** 按租期和执行编号扫描超时尝试，首页 cursor 为空。 */
    List<RecoveryCandidate> expired(@Param("shard") ShardLease shard, @Param("deadline") LocalDateTime deadline,
                                    @Param("cursor") RecoveryCandidate cursor, @Param("limit") int limit);

    /** 按下次重试时间和执行编号扫描，已耗尽尝试次数的执行不能再入队。 */
    List<RecoveryCandidate> retries(@Param("shard") ShardLease shard, @Param("deadline") LocalDateTime deadline,
                                    @Param("cursor") RecoveryCandidate cursor, @Param("limit") int limit,
                                    @Param("status") String status, @Param("maxAttempts") int maxAttempts);

    /** 在给定执行编号区间查缺消息和已发布但长期未被领取的尝试。 */
    List<WaitingIssue> waiting(@Param("shard") ShardLease shard, @Param("cursor") long cursor,
                               @Param("lastId") long lastId, @Param("seconds") int seconds, @Param("limit") int limit);

    /** 取得分片锁后调用，仅锁定仍指向原尝试的执行。跳过其他事务占用的行。 */
    Optional<LockedExecution> lockExecution(@Param("shard") ShardLease shard,
                                            @Param("candidate") RecoveryCandidate candidate);

    /** 持有执行锁时尝试锁定处理记录，锁冲突或记录消失时返回空。 */
    Optional<Boolean> lockUnfinished(@Param("shard") ShardLease shard, @Param("candidate") RecoveryCandidate candidate);

    /** 用数据库时间再次确认已到期，返回实际推进的行数。 */
    int advanceRetry(@Param("executionId") long executionId, @Param("nextAttempt") int nextAttempt);
}
