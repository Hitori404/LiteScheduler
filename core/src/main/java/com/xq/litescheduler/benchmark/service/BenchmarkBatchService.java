package com.xq.litescheduler.benchmark.service;

import com.xq.litescheduler.benchmark.dto.BatchCleanupDTO;
import com.xq.litescheduler.benchmark.dto.BatchRegisterDTO;
import com.xq.litescheduler.benchmark.vo.BatchCleanupVO;
import com.xq.litescheduler.benchmark.vo.BatchRegistrationVO;
import com.xq.litescheduler.benchmark.vo.BatchStopVO;

/** 集群压测批次的写接口，先校验管理凭据，再校验参数并执行对应事务。 */
public interface BenchmarkBatchService {
    /** 以运行 UUID 幂等登记计划并返回回执。同一运行编号使用不同参数时拒绝操作。 */
    BatchRegistrationVO register(String provided, BatchRegisterDTO request);

    /** 暂停本批全部计划，保留在途执行并返回剩余数量。计划状态不符时回滚。 */
    BatchStopVO stop(String provided, String id);

    /** 仅在报告凭据及存储过程复核均通过时清理，返回本次实际删除的明细数量。 */
    BatchCleanupVO clean(String provided, String id, BatchCleanupDTO proof);
}
