package com.xq.litescheduler.messaging;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证同一条待发消息的重发时间及告警条件。 */
class PublishFailureTests {

    /** 普通失败逐次翻倍，达到 60 秒后仍可重发。无入参，无返回值。 */
    @Test
    @DisplayName("重发间隔达到上限后仍继续重试并附加抖动")
    void retriesContinueAfterReachingMaximumDelay() {
        PublishFailure failure = new PublishFailure("确认超时", false);
        int[] baseMillis = {1000, 2000, 4000, 8000, 16000, 32000, 60000, 60000};
        // 按规格表逐项校验基础间隔，并预留 1 至 500 毫秒抖动。
        for (int index = 0; index < baseMillis.length; index++) {
            assertThat(failure.retryDelayMillis(index + 1)).isBetween(baseMillis[index] + 1, baseMillis[index] + 500);
        }
        assertThat(failure.retryDelayMillis(100000)).isBetween(60001, 60500);
    }

    /** 普通失败仅在第 11 次告警，路由错误首次即告警并降低重发频率。无入参，无返回值。 */
    @Test
    @DisplayName("普通失败在第十一次告警，路由失败首次即告警")
    void alertAtElevenFailuresOrImmediatelyForUnroutableMessages() {
        PublishFailure timeout = new PublishFailure("确认超时", false);
        assertThat(timeout.shouldAlert(10)).isFalse();
        assertThat(timeout.shouldAlert(11)).isTrue();
        assertThat(timeout.shouldAlert(12)).isFalse();

        PublishFailure returned = new PublishFailure("NO_ROUTE", true);
        assertThat(returned.shouldAlert(1)).isTrue();
        assertThat(returned.retryDelayMillis(1)).isBetween(60001, 60500);
    }
}
