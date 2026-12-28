package com.xq.admin.batch.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 压测批次的跨表只读投影。各查询由调用方放在同一事务快照内执行。 */
@Mapper
public interface ClusterBatchMapper {
    /** 读取指定批次和数据库的 UTC 采样时刻，未登记时为空。 */
    Optional<Batch> findBatch(@Param("id") String id);

    /** 按节点编号统计心跳有效的节点及当前可调度分片，含零分片节点。 */
    List<NodeShards> listShards(@Param("sampledAt") LocalDateTime sampledAt,
                                @Param("heartbeatCutoff") LocalDateTime heartbeatCutoff);

    /** 按计划编号读取批次归属，计划丢失时仍返回关联记录。 */
    List<Job> listJobs(@Param("id") String id);

    /** 读取全部执行及当前尝试的完成时间，尚未执行时返回空列表。 */
    List<Execution> listExecutions(@Param("id") String id);

    /** 汇总全部尝试数和未完成尝试数。 */
    Attempts countAttempts(@Param("id") String id);

    /** 汇总消息数、首轮已发布数及投递尚未确认的消息数。 */
    Messages countMessages(@Param("id") String id);

    /** 批次登记及采样时间均为 UTC，尚未停止时 stoppedAt 为空。 */
    record Batch(int registered, String cronExpression, LocalDateTime firstFireTime, LocalDateTime startedAt,
                 LocalDateTime stoppedAt, boolean cleaned, LocalDateTime sampledAt) {
    }

    /** 节点编号及仍处于有效租约内、未交接的分片数。 */
    record NodeShards(String nodeId, long shardCount) {
    }

    /** 计划编号及启用状态；若计划表记录已丢失，enabled 为空。 */
    record Job(long jobId, Boolean enabled) {
    }

    /** 执行与当前尝试快照。完成时间可空，不能用领取时间代替。 */
    record Execution(long jobId, LocalDateTime scheduledTime, String status,
                     int currentAttempt, LocalDateTime finishedAt) {
    }

    /** 统计所有尝试，包括重试和未完成尝试。 */
    record Attempts(long total, long active) {
    }

    /** 首次发布数量与全部投递是否已确认分别统计。 */
    record Messages(long total, long sent, long pending) {
    }
}
