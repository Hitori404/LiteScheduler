package com.xq.admin.batch;

/** 对独立存储的报告重新核验批次、模式和持久化状态。 */
public interface ReportEvidence {
    boolean saved(String runId);
}
