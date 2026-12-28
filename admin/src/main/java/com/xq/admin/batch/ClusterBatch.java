package com.xq.admin.batch;

import java.util.List;
import java.util.Map;

/** 集群压测批次接口。写请求经就绪实例执行，采样返回与既有报告兼容的动态指标。 */
public interface ClusterBatch {
    /** 登记批次并返回首次采样，编号须为 UUID，计划数量与 Cron 由上层校验。 */
    Map<String, Object> start(String id, int count, String cronExpression);

    /** 暂停批次计划并重新采样；在途执行仍可继续。 */
    Map<String, Object> stop(String id);

    /** 核实本批次已保存的同名报告后删除明细。报告或投递状态不确定时拒绝操作。 */
    Map<String, Object> clean(String id, String reportId);

    /** 在同一只读事务中对账，返回统计与清理条件，未登记的批次报错。 */
    Map<String, Object> sample(String id);

    /** 仅缺失计数为零且三项异常清单均明确为空时，允许继续核对清理条件。 */
    static boolean occurrencesResolved(Map<String, Object> report) {
        return report.get("missingCount") instanceof Number count && count.longValue() == 0
                && List.of().equals(report.get("missing"))
                && List.of().equals(report.get("duplicates"))
                && List.of().equals(report.get("unexpected"));
    }
}
