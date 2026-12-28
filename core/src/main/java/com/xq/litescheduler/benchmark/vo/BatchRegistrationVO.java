package com.xq.litescheduler.benchmark.vo;

import java.time.Instant;
import java.util.List;

/**
 * 批次登记回执。
 *
 * @param batchId 批次 UUID
 * @param registered 最初登记的计划数量
 * @param jobIds 当前仍保留的计划编号列表，按数值升序
 * @param cronExpression 计划的六段 Cron
 * @param firstFireTime 首次计划触发的 UTC 时刻
 * @param stopped 是否已停止生成新执行
 * @param cleaned 是否已清理明细
 */
public record BatchRegistrationVO(String batchId, int registered, List<String> jobIds, String cronExpression,
                                  Instant firstFireTime, boolean stopped, boolean cleaned) {
}
