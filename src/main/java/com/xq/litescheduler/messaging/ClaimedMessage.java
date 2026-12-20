package com.xq.litescheduler.messaging;

/**
 * 一轮领取的快照。失败次数和凭证只在分发器内部使用。
 *
 * @param messageId 重发时保持不变的消息编号
 * @param executionId 本次执行编号
 * @param attemptNo 业务执行尝试编号
 * @param failureCount 领取前的连续发布失败次数
 * @param claimToken 本轮领取凭证
 */
public record ClaimedMessage(long messageId, long executionId, int attemptNo, long failureCount, String claimToken) {
}
