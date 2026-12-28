package com.xq.litescheduler.execution;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** 核对业务重试状态、延迟和剩余尝试次数。 */
class BusinessRetryTests {

    private final BusinessRetry retry = new BusinessRetry(7);
    private final LocalDateTime retryTime = LocalDateTime.of(2099, 1, 1, 0, 0);

    @ParameterizedTest
    @CsvSource({"1,7000000", "2,14000000"})
    @DisplayName("前两次临时失败按倍增延时和毫秒抖动等待下一次尝试")
    void transientFailureWaitsForTheNextAttempt(int attempt, long baseMicros) {
        BusinessRetry.Outcome outcome = retry.afterAttempt(attempt, new IllegalStateException("临时故障"));
        assertThat(outcome.attemptResult()).isEqualTo("FAILED");
        assertThat(outcome.executionStatus()).isEqualTo("RETRY_WAIT");
        assertThat(outcome.retryDelayMicros()).isBetween(baseMicros + 1_000, baseMicros + 500_000);
        assertThat(outcome.retryDelayMicros() % 1_000).isZero();
        assertThat(BusinessRetry.nextAttempt(outcome.executionStatus(), attempt, retryTime))
                .hasValue(attempt + 1);
    }

    @Test
    @DisplayName("成功、不可重试的错误和第三次失败均不保留重试时间")
    void terminalResultsClearTheRetryTime() {
        assertThat(retry.afterAttempt(3, null)).isEqualTo(new BusinessRetry.Outcome("SUCCESS", "SUCCESS", null));
        BusinessRetry.Outcome failed = new BusinessRetry.Outcome("FAILED", "FAILED", null);
        assertThat(retry.afterAttempt(1, new IllegalArgumentException())).isEqualTo(failed);
        assertThat(retry.afterAttempt(3, new IllegalStateException("执行租约超时"))).isEqualTo(failed);
    }

    @Test
    @DisplayName("仅有效的等待重试状态且有剩余次数时允许安排下一次尝试")
    void onlyAValidWaitWithAttemptsLeftCanBeAdvancedOrRescheduled() {
        for (String status : new String[]{"WAITING", "RUNNING", "SUCCESS", "FAILED", "CANCELLED"}) {
            assertThat(BusinessRetry.nextAttempt(status, 1, retryTime)).isEmpty();
        }
        assertThat(BusinessRetry.nextAttempt("RETRY_WAIT", 1, null)).isEmpty();
        for (int attempt : new int[]{0, 3, 4}) {
            assertThat(BusinessRetry.nextAttempt("RETRY_WAIT", attempt, retryTime)).isEmpty();
        }
    }

    @Test
    @DisplayName("业务失败和恢复扫描均遵循创建执行时保存的尝试上限")
    void respectsSnapshotLimit() {
        Throwable failure = new IllegalStateException("执行租约超时");
        assertThat(retry.afterAttempt(1, failure, 1).executionStatus()).isEqualTo("FAILED");
        assertThat(retry.afterAttempt(1, failure, 2).executionStatus()).isEqualTo("RETRY_WAIT");
        assertThat(BusinessRetry.nextAttempt("RETRY_WAIT", 1, retryTime, 2)).hasValue(2);
        assertThat(BusinessRetry.nextAttempt("RETRY_WAIT", 2, retryTime, 2)).isEmpty();
    }

    @Test
    @DisplayName("拒绝为零的基础重试间隔")
    void requiresPositiveBaseDelay() {
        assertThatIllegalArgumentException().isThrownBy(() -> new BusinessRetry(0));
    }
}
