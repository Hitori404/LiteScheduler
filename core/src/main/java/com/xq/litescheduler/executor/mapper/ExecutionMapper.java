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

    /** 核验同一消息、执行、尝试的三个编号。 */
    boolean matchesOutbox(@Param("message") ExecutionMessage message);

    /** 只有当前尝试仍在等待时才可领取，返回受影响行数。 */
    int claimWaiting(@Param("message") ExecutionMessage message);

    /** 竞争失败后锁定执行并重查状态，记录缺失时为空。 */
    Optional<Boolean> lockWaiting(@Param("message") ExecutionMessage message);

    /** 仅对本实例同一次投递的未结束尝试允许恢复执行快照。 */
    boolean hasDelivery(@Param("message") ExecutionMessage message, @Param("executorId") String executorId,
                        @Param("deliveryToken") String deliveryToken);

    /** 同一数据库时刻生成两个期限，首次租约不超过总运行期限。 */
    int insertAttempt(@Param("executionId") long executionId, @Param("executorId") String executorId,
                      @Param("deliveryToken") String deliveryToken, @Param("leaseSeconds") int leaseSeconds,
                      @Param("maxRunSeconds") int maxRunSeconds);

    /** 按执行编号读取调度时保留的原始计划与 UTC 时间。 */
    Optional<Snapshot> findSnapshot(@Param("executionId") long executionId);

    /** 领取事务回滚后按执行编号和尝试号复核是否存在。 */
    boolean attemptExists(@Param("message") ExecutionMessage message);

    /** 先锁定执行，要求本轮尝试正在运行。 */
    Optional<Boolean> lockRunning(@Param("message") ExecutionMessage message);

    /** 再锁定尝试并检查实例归属，此时尚不判断期限。 */
    Optional<Boolean> lockOwnedAttempt(@Param("message") ExecutionMessage message,
                                       @Param("executorId") String executorId);

    /** 基于数据库时钟返回两个期限中较短者的剩余微秒数。 */
    Optional<Long> remainingLeaseMicros(@Param("message") ExecutionMessage message,
                                        @Param("executorId") String executorId);

    /** 锁后按当前时间续租，不得越过最长运行期限或复活过期尝试。 */
    int renew(@Param("message") ExecutionMessage message, @Param("leaseSeconds") int leaseSeconds);

    /** 正常结束和超时恢复使用互斥的租约条件，错误信息最多保存 512 字符。 */
    int finishAttempt(@Param("executionId") long executionId, @Param("attemptNo") int attemptNo,
                      @Param("result") String result, @Param("error") String error,
                      @Param("timedOut") boolean timedOut);

    /** 根据尝试结束时间安排重试，无重试时保留空值。执行更新未命中须回滚尝试结果。 */
    int finishExecution(@Param("executionId") long executionId, @Param("attemptNo") int attemptNo,
                        @Param("status") String status, @Param("retryDelayMicros") Long retryDelayMicros);

    /** 调度时的任务编号、任务名与 UTC 计划时间。保持数据库 DATETIME 的本地时间表示。 */
    record Snapshot(long jobId, String jobName, LocalDateTime scheduledTime) {
    }
}
