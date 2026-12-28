package com.xq.admin.batch;

/** 对独立存储的报告重新核验批次、模式和持久化状态。 */
public interface ReportEvidence {
    /** 按运行编号重新读取报告。记录缺失、损坏或仍有未核实的执行时返回 false。 */
    boolean saved(String runId);
}
