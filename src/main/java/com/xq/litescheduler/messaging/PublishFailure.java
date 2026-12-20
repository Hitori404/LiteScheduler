package com.xq.litescheduler.messaging;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 一次未确认发布成功的原因。
 *
 * @param reason 可供排查的错误信息
 * @param unroutable 是否收到目标队列无法路由的退回
 */
public record PublishFailure(String reason, boolean unroutable) {

    private static final int[] baseSeconds = {1, 2, 4, 8, 16, 32, 60};

    /**
     * 按本次失败后的连续次数安排重发，附加少量抖动以分散同时到期的消息。
     *
     * @param failureCount 本次在内的连续发布失败次数，从 1 开始
     * @return 从当前时间起等待的毫秒数
     */
    public int RetryDelayMillis(long failureCount) {
        int index = (int) Math.min(failureCount, baseSeconds.length) - 1;
        if (unroutable) {
            index = baseSeconds.length - 1;
        }
        int jitterMillis = ThreadLocalRandom.current().nextInt(1, 501);
        return baseSeconds[index] * 1000 + jitterMillis;
    }

    /**
     * 识别路由错误和首次达到连续失败阈值的消息。
     *
     * @param failureCount 本次在内的连续发布失败次数
     * @return 本次失败需要告警时返回 true
     */
    public boolean ShouldAlert(long failureCount) {
        return unroutable || failureCount == 11;
    }
}
