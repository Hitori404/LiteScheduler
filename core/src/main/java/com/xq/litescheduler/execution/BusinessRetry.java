package com.xq.litescheduler.execution;

import java.time.LocalDateTime;
import java.util.OptionalInt;
import java.util.concurrent.ThreadLocalRandom;

/** 业务重试按已结束的尝试计数，首次尝试也占一次机会。 */
public record BusinessRetry(int baseSeconds) {

    /** 每次执行最多尝试三次，首次领取也计入。 */
    public static final int MAX_ATTEMPTS = 3;
    /** 业务失败后仍有重试机会，且下次重试时间已登记。 */
    public static final String WAITING_STATUS = "RETRY_WAIT";

    /** 基础间隔单位为秒，非正值无法建立重试策略。 */
    public BusinessRetry {
        if (baseSeconds <= 0) {
            throw new IllegalArgumentException("业务重试基础间隔必须为正数");
        }
    }

    /** 尝试结果和本次执行的状态分别写回。等待时间从数据库记录的结束时刻起算。 */
    public record Outcome(String attemptResult, String executionStatus, Long retryDelayMicros) {}

    /** 业务异常和执行超时共用同一规则，参数错误直接结束本次执行。 */
    public Outcome afterAttempt(int attemptNo, Throwable failure) {
        if (failure == null) {
            return new Outcome("SUCCESS", "SUCCESS", null);
        }
        if (failure instanceof IllegalArgumentException || !hasNextAttempt(attemptNo)) {
            return new Outcome("FAILED", "FAILED", null);
        }
        int jitterMillis = ThreadLocalRandom.current().nextInt(1, 501);
        long delayMicros = baseSeconds * 1_000_000L * attemptNo + jitterMillis * 1000L;
        return new Outcome("FAILED", WAITING_STATUS, delayMicros);
    }

    /** 立即重试和到期恢复都核对锁定行。是否到期由写入语句使用数据库时间判断。 */
    public static OptionalInt nextAttempt(String status, int currentAttempt, LocalDateTime nextRetryTime) {
        if (!WAITING_STATUS.equals(status) || !hasNextAttempt(currentAttempt) || nextRetryTime == null) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(currentAttempt + 1);
    }

    private static boolean hasNextAttempt(int attemptNo) {
        return attemptNo > 0 && attemptNo < MAX_ATTEMPTS;
    }
}
