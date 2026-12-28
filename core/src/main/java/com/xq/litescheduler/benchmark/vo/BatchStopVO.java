package com.xq.litescheduler.benchmark.vo;

import java.time.Instant;

/**
 * 批次暂停结果。
 *
 * @param batchId 批次 UUID
 * @param paused 已停止的计划数量
 * @param remaining 尚未结束的执行数量
 * @param stopped 暂停成功后为真
 * @param stoppedAt 取得计划锁之后记录的 UTC 停止时刻
 * @param cleaned 是否已清理明细
 */
public record BatchStopVO(String batchId, int paused, long remaining, boolean stopped, Instant stoppedAt,
                          boolean cleaned) {
}
