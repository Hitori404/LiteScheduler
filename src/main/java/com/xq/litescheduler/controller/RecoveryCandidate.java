package com.xq.litescheduler.controller;

import java.time.LocalDateTime;

/** 一次恢复扫描看到的执行编号、尝试号和分页用的原截止时间，提交时重新核对条件。 */
public record RecoveryCandidate(long executionId, int attemptNo, LocalDateTime dueTime) {
}
