package com.xq.litescheduler.execution;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class BusinessRetryTests {

    private final BusinessRetry retry = new BusinessRetry(7);
    private final LocalDateTime retryTime = LocalDateTime.of(2099, 1, 1, 0, 0);

    @ParameterizedTest
    @CsvSource({"1,7000000", "2,14000000"})
    void transientFailureWaitsForTheNextAttempt(int attempt, long baseMicros) {
        var outcome = retry.AfterAttempt(attempt, new IllegalStateException("临时故障"));
        assertThat(outcome.attemptResult()).isEqualTo("FAILED");
        assertThat(outcome.executionStatus()).isEqualTo("RETRY_WAIT");
        assertThat(outcome.retryDelayMicros()).isBetween(baseMicros + 1_000, baseMicros + 500_000);
        assertThat(outcome.retryDelayMicros() % 1_000).isZero();
        assertThat(BusinessRetry.NextAttempt(outcome.executionStatus(), attempt, retryTime))
                .hasValue(attempt + 1);
    }

    @Test
    void terminalResultsClearTheRetryTime() {
        assertThat(retry.AfterAttempt(3, null)).isEqualTo(new BusinessRetry.Outcome("SUCCESS", "SUCCESS", null));
        var failed = new BusinessRetry.Outcome("FAILED", "FAILED", null);
        assertThat(retry.AfterAttempt(1, new IllegalArgumentException())).isEqualTo(failed);
        assertThat(retry.AfterAttempt(3, new IllegalStateException("执行租约超时"))).isEqualTo(failed);
    }

    @Test
    void onlyAValidWaitWithAttemptsLeftCanBeAdvancedOrRescheduled() {
        for (String status : new String[]{"WAITING", "RUNNING", "SUCCESS", "FAILED", "CANCELLED"}) {
            assertThat(BusinessRetry.NextAttempt(status, 1, retryTime)).isEmpty();
        }
        assertThat(BusinessRetry.NextAttempt("RETRY_WAIT", 1, null)).isEmpty();
        for (int attempt : new int[]{0, 3, 4}) {
            assertThat(BusinessRetry.NextAttempt("RETRY_WAIT", attempt, retryTime)).isEmpty();
        }
    }

    @Test
    void requiresPositiveBaseDelay() {
        assertThatIllegalArgumentException().isThrownBy(() -> new BusinessRetry(0));
    }
}
