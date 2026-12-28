package com.xq.litescheduler.benchmark.vo;

/**
 * 批次清理回执。
 *
 * @param batchId 批次 UUID
 * @param reportId 对应的报告编号
 * @param cleaned 清理成功后为真
 * @param alreadyCleaned 本次请求前是否已完成清理
 * @param counts 本次真正删除的记录数量，重复清理时均为零
 */
public record BatchCleanupVO(String batchId, String reportId, boolean cleaned, boolean alreadyCleaned, Counts counts) {
    /** 本次实际删除的计划、执行、尝试和消息数。 */
    public record Counts(long jobs, long executions, long attempts, long messages) {
    }
}
