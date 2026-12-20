package com.xq.litescheduler.controller;

/** 一次恢复扫描看到的执行编号和尝试号，提交时必须重新核对。 */
public record RecoveryCandidate(long executionId, int attemptNo) {
}
