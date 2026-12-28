package com.xq.litescheduler.executor.mapper;

import com.xq.litescheduler.executor.ExecutionMessage;
import java.time.LocalDateTime;
import java.util.Optional;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 执行与尝试的原子更新及行锁。加锁和租约时间复核必须使用同一事务内的不同语句。 */
@Mapper
public interface ExecutionMapper {
    /** 校验执行、尝试与消息表所需的列，不读取业务数据。 */
    void checkSchema();

    /** 核验投递的三个编号。找不到对应执行时返回空，匹配后返回是否属于程序执行。 */
    Optional<Boolean> findProgramFlag(@Param("message") ExecutionMessage message);

    /** 运行容器未就绪时将当前尝试的原消息延迟一秒投递，返回受影响行数。 */
    int deferProgram(@Param("messageId") long messageId);

    /** 只有当前尝试仍在等待时才可领取，返回受影响行数。 */
    int claimWaiting(@Param("message") ExecutionMessage message);

    /** 竞争失败后锁定执行并重查状态，记录缺失时为空。 */
    Optional<Boolean> lockWaiting(@Param("message") ExecutionMessage message);

    /** 仅对本实例同一次投递的未结束尝试允许恢复执行快照。 */
    boolean hasDelivery(@Param("message") ExecutionMessage message, @Param("executorId") String executorId,
                        @Param("deliveryToken") String deliveryToken);

    /** 同一数据库时刻生成两个期限，首次租约不超过总运行期限。 */
    int insertAttempt(AttemptClaim claim);

    /** 按执行编号读取调度时保留的原始计划与 UTC 时间。 */
    Optional<Snapshot> findSnapshot(@Param("executionId") long executionId);

    /** 领取事务回滚后按执行编号和尝试号复核是否存在。 */
    boolean attemptExists(@Param("message") ExecutionMessage message);

    /** 先锁定正在运行的本轮执行，program 非空时还要核对执行类型。 */
    Optional<Boolean> lockRunning(@Param("message") ExecutionMessage message, @Param("program") Boolean program);

    /** 再锁定尝试并检查实例归属，此时尚不判断期限。 */
    Optional<Boolean> lockOwnedAttempt(@Param("message") ExecutionMessage message,
                                       @Param("executorId") String executorId);

    /** 基于数据库时钟返回两个期限中较短者的剩余微秒数。 */
    Optional<Long> remainingLeaseMicros(@Param("message") ExecutionMessage message,
                                        @Param("executorId") String executorId);

    /** 锁后按当前时间续租，不得越过最长运行期限或复活过期尝试。 */
    int renew(@Param("message") ExecutionMessage message, @Param("leaseSeconds") int leaseSeconds);

    /** 在事务锁保护下读取该执行快照允许的最大尝试次数。 */
    int getMaxAttempts(@Param("executionId") long executionId);

    /** 正常结束和超时恢复使用互斥的租约条件，返回写入的行数。 */
    int finishAttempt(AttemptCompletion completion);

    /** 根据尝试结束时间安排重试，无重试时保留空值。执行更新未命中须回滚尝试结果。 */
    int finishExecution(@Param("executionId") long executionId, @Param("attemptNo") int attemptNo,
                        @Param("status") String status, @Param("retryDelayMicros") Long retryDelayMicros);

    /** 执行领取时的节点、实例、投递凭据和默认秒级期限，无集群组件时节点编号可空。 */
    record AttemptClaim(long executionId, String nodeId, String executorId, String deliveryToken,
                        int leaseSeconds, int maxRunSeconds) {
    }

    /** 本次尝试的终态。只有实际收到进程结果才写退出码与 UTC 起止时间。 */
    record AttemptCompletion(long executionId, int attemptNo, String result, String error, boolean timedOut,
                             Integer exitCode, LocalDateTime startedAt, LocalDateTime endedAt) {
    }

    /** 手动触发使用创建时间，程序资源及参数取本次执行快照，模拟执行时均可空。 */
    record Snapshot(long jobId, String jobName, LocalDateTime scheduledTime, Long resourceId, String programArguments) {
    }
}
