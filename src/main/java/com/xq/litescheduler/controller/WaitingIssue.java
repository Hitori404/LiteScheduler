package com.xq.litescheduler.controller;

/** 排队异常涉及的执行、尝试和消息编号。消息编号为空时表示缺少对应消息。 */
public record WaitingIssue(long executionId, int attemptNo, Long messageId) {
}
