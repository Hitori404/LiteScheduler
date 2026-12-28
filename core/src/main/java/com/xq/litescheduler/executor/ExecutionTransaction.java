package com.xq.litescheduler.executor;

import com.xq.litescheduler.execution.BusinessRetry;
import com.xq.litescheduler.executor.mapper.ExecutionMapper;
import com.xq.litescheduler.executor.mapper.ExecutionMapper.AttemptClaim;
import com.xq.litescheduler.executor.mapper.ExecutionMapper.AttemptCompletion;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.program.AttemptFiles;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/** 在 MySQL 短事务中领取执行尝试，实例重启时重新生成执行器编号。 */
@Component
public class ExecutionTransaction {

    private final ExecutionMapper mapper;
    private final String executorId = UUID.randomUUID().toString();
    private final int leaseSeconds;
    private final int maxRunSeconds;
    private final BusinessRetry retry;
    private final ClusterLeases cluster;
    private final AttemptFiles files;

    /**
     * 设置事务客户端和执行租约参数。
     *
     * @param mapper 参与 Spring 事务的执行映射器
     * @param leaseSeconds 每次领取或续租的有效秒数
     * @param maxRunSeconds 从领取开始计算的最长运行秒数
     * @param retryBaseSeconds 首次业务重试的基础等待秒数
     */
    public ExecutionTransaction(ExecutionMapper mapper, int leaseSeconds, int maxRunSeconds, int retryBaseSeconds) {
        this(mapper, leaseSeconds, maxRunSeconds, retryBaseSeconds, Optional.empty(), Optional.empty());
    }

    /** 配置租约与重试策略。启用集群和原卷暂存时，领取事务同时绑定节点和输出卷。 */
    @Autowired
    public ExecutionTransaction(ExecutionMapper mapper,
                                @Value("${litescheduler.executor.lease-seconds:30}") int leaseSeconds,
                                @Value("${litescheduler.executor.max-run-seconds:300}") int maxRunSeconds,
                                @Value("${litescheduler.executor.retry-base-seconds:5}") int retryBaseSeconds,
                                Optional<ClusterLeases> cluster, Optional<AttemptFiles> files) {
        if (leaseSeconds <= 0 || maxRunSeconds <= 0) {
            throw new IllegalArgumentException("执行租约和最长运行时间必须为正数");
        }
        this.mapper = mapper;
        this.cluster = cluster.orElse(null);
        this.files = files.orElse(null);
        this.leaseSeconds = leaseSeconds;
        this.maxRunSeconds = maxRunSeconds;
        this.retry = new BusinessRetry(retryBaseSeconds);
    }

    /** 返回本次进程启动生成的执行器编号。 */
    public String executorId() {
        return executorId;
    }

    /** 启动消费前检查执行和尝试表，防止旧库收到消息后陷入等待。无入参，无返回值。 */
    public void checkSchema() {
        mapper.checkSchema();
    }

    /**
     * 只有成功将当前尝试从 WAITING 改为 RUNNING 的实例才登记租约并取出原始快照。
     *
     * @param message 队列收到的执行消息
     * @param deliveryToken 本次投递的唯一凭证，数据库重查时沿用，队列重投时更新
     * @return 事务提交后可执行的快照，旧消息或重复投递返回空
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public Optional<JobExecution> claim(ExecutionMessage message, UUID deliveryToken) {
        return claim(message, deliveryToken, () -> false);
    }

    /**
     * 先核验消息编号，仅程序任务探测本机运行容器。容器未就绪时延后投递，不消耗尝试次数。
     *
     * @param message 队列收到的执行消息
     * @param deliveryToken 当前投递的唯一凭据，也是本次程序输出的隔离目录编号
     * @param programReady 在取得执行行锁之前进行的运行容器探测
     * @return 已提交的执行快照，或因重投、延期而不执行业务的空结果
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public Optional<JobExecution> claim(ExecutionMessage message, UUID deliveryToken, BooleanSupplier programReady) {
        boolean program = mapper.findProgramFlag(message)
                .orElseThrow(() -> new InvalidExecutionMessageException("三个编号与 job_outbox 不匹配"));
        if (program && !programReady.getAsBoolean()) {
            mapper.deferProgram(message.messageId());
            return Optional.empty();
        }
        // 竞争未命中后锁定并重读已提交状态，仍在等待本次尝试时重新领取。
        while (true) {
            int updated = mapper.claimWaiting(message);
            if (updated == 1) {
                break;
            }
            Optional<Boolean> waiting = mapper.lockWaiting(message);
            if (waiting.isEmpty()) {
                throw new InvalidExecutionMessageException("job_outbox 对应的执行不存在");
            }
            if (!waiting.get()) {
                // 只有本次投递提交后丢失响应，才允许取回原快照。普通重投使用新凭证。
                boolean committed = mapper.hasDelivery(message, executorId, deliveryToken.toString());
                if (committed && isActive(message)) {
                    return Optional.of(readSnapshot(message.executionId(), deliveryToken));
                }
                return Optional.empty();
            }
        }
        mapper.insertAttempt(new AttemptClaim(message.executionId(), cluster == null ? null : cluster.nodeId(),
                executorId, deliveryToken.toString(), leaseSeconds, maxRunSeconds));
        if (program && files != null) {
            files.reserve(message.executionId(), message.attemptNo());
        }
        return Optional.of(readSnapshot(message.executionId(), deliveryToken));
    }

    /** 按执行编号读取调度时的快照，返回原任务和原计划时间。 */
    private JobExecution readSnapshot(long executionId, UUID deliveryToken) {
        return mapper.findSnapshot(executionId)
                .map(snapshot -> new JobExecution(snapshot.jobId(), snapshot.jobName(),
                        snapshot.scheduledTime().toInstant(ZoneOffset.UTC), snapshot.resourceId(),
                        snapshot.programArguments(), snapshot.resourceId() == null ? null : deliveryToken))
                .orElseThrow(() -> new EmptyResultDataAccessException(1));
    }

    /** 在领取事务回滚后核对消息，数据库已登记相同执行和尝试编号时返回 true。 */
    public boolean attemptExists(ExecutionMessage message) {
        return mapper.attemptExists(message);
    }

    /**
     * 按执行、尝试的顺序锁定当前记录。等到两把锁都拿到后，再用下一条语句的数据库时间判断租约。
     *
     * @param message 本轮消息
     * @param program 程序结果为 true，模拟成功为 false，续租或无进程结果的失败为空
     * @return 本实例仍持有未结束的当前尝试时返回 true，尚未检查到期时间
     */
    private boolean lockCurrentAttempt(ExecutionMessage message, Boolean program) {
        boolean running = mapper.lockRunning(message, program).orElse(false);
        if (!running) {
            return false;
        }
        return mapper.lockOwnedAttempt(message, executorId).orElse(false);
    }

    /**
     * 按数据库已提交状态核对本轮执行权。
     *
     * @param message 本轮消息
     * @return 当前执行、尝试、实例和两个截止时间都有效时返回 true
     */
    public boolean isActive(ExecutionMessage message) {
        return remainingLeaseMicros(message) > 0;
    }

    /** 按本轮消息核对执行权，返回数据库确认的剩余微秒数，失效时为 0。 */
    public long remainingLeaseMicros(ExecutionMessage message) {
        return mapper.remainingLeaseMicros(message, executorId).orElse(0L);
    }

    /**
     * 在最长运行期限内延长仍有效的执行租约。
     *
     * @param message 需要续租的消息
     * @return 续租成功或已达到上限但仍有效时返回 true
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean renew(ExecutionMessage message) {
        if (!lockCurrentAttempt(message, null)) {
            return false;
        }
        int updated = mapper.renew(message, leaseSeconds);
        // 截止时间已封顶时，部分 JDBC 配置只返回实际改变的行数。
        return updated == 1 || isActive(message);
    }

    /**
     * 同一事务内结束当前尝试并更新执行，两项写入一起提交。
     *
     * @param message 本轮消息
     * @param failure 业务异常，成功时为空
     * @return 写回成功返回 true，执行权失效时返回 false
     */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean finish(ExecutionMessage message, Throwable failure) {
        if (!lockCurrentAttempt(message, failure == null ? Boolean.FALSE : null)) {
            return false;
        }
        return complete(message.executionId(), message.attemptNo(), failure, false, null);
    }

    /** 在有效程序租约内提交真实退出码和进程起止时刻，旧尝试或模拟执行拒绝写回。 */
    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public boolean finishProgram(ExecutionMessage message, ProgramResult result) {
        if (!lockCurrentAttempt(message, true)) {
            return false;
        }
        Throwable failure = result.exitCode() == 0 ? null
                : new IllegalStateException("Python 程序退出码 " + result.exitCode());
        return complete(message.executionId(), message.attemptNo(), failure, false, result);
    }

    /** 输入已锁定的执行编号 executionId 和当前尝试号 attemptNo，超时结果落库才返回 true。 */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public boolean timeout(long executionId, int attemptNo) {
        return complete(executionId, attemptNo, new IllegalStateException("执行租约超时"), true, null);
    }

    /** 按执行编号、尝试号、失败原因和超时标记结束已锁定的尝试，返回是否成功写回。 */
    private boolean complete(long executionId, int attemptNo, Throwable failure, boolean timedOut,
                             ProgramResult process) {
        BusinessRetry.Outcome outcome = failure == null ? retry.afterAttempt(attemptNo, null)
                : retry.afterAttempt(attemptNo, failure, mapper.getMaxAttempts(executionId));
        String error = failure == null ? null : failure.getMessage();
        if (failure != null && error == null) {
            error = failure.getClass().getSimpleName();
        }
        AttemptCompletion completion = new AttemptCompletion(executionId, attemptNo, outcome.attemptResult(),
                error, timedOut, process == null ? null : process.exitCode(),
                process == null ? null : ProgramResult.time(process.startedAt()),
                process == null ? null : ProgramResult.time(process.endedAt()));
        int finished = mapper.finishAttempt(completion);
        if (finished == 0) {
            return false;
        }
        int updated = mapper.finishExecution(executionId, attemptNo, outcome.executionStatus(),
                outcome.retryDelayMicros());
        if (updated != 1) {
            throw new IllegalStateException("执行状态写回失败，回滚本次尝试结果");
        }
        return true;
    }

    /** 返回每次续租前最多等待的毫秒数，按较短期限的三分之一计算。无入参。 */
    public long renewalIntervalMillis() {
        return Math.min(leaseSeconds, maxRunSeconds) * 1000L / 3;
    }
}
