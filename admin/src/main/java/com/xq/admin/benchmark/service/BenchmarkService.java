package com.xq.admin.benchmark.service;

import com.xq.admin.benchmark.dto.BenchmarkCreateDTO;
import com.xq.admin.benchmark.dto.ReportQueryDTO;
import com.xq.admin.benchmark.vo.ReportPageVO;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 协调当前集群和隔离实验。快照、报告保留各实验脚本及历史版本提供的动态指标。 */
public interface BenchmarkService {
    /** 校验压测参数并异步启动，返回初始快照。相同模式有未完成实验时拒绝启动。 */
    Map<String, Object> start(BenchmarkCreateDTO request);

    /** 按运行编号读取最新快照，运行已退出时回读报告，无记录时报错。 */
    Map<String, Object> snapshot(UUID id);

    /** 返回指定模式的活动实验快照，没有活动实验时返回空对象。 */
    Map<String, Object> active(String mode);

    /** 请求停止实验并返回当前快照，终态以实验实际停止和清理结果为准。 */
    Map<String, Object> stop(UUID id);

    /**
     * 若序列号尚未变化，最多等待一次心跳周期。
     *
     * @param id 运行编号
     * @param sequence 上次已发送的序列号
     * @return 最新快照，服务关闭时返回空值
     * @throws InterruptedException 等待期间线程被中断
     */
    Optional<Map<String, Object>> awaitSnapshot(UUID id, Object sequence) throws InterruptedException;

    /** 按条件分页读取报告，非法时间范围、模式或分页参数将被拒绝。 */
    ReportPageVO list(ReportQueryDTO query);

    /** 返回指定报告，并在可用时附上当前批次的清理条件。 */
    Map<String, Object> report(UUID id);

    /** 核实已落盘报告和实时状态后清理批次明细，返回删除计数，保留报告。 */
    Map<String, Object> clean(UUID id);
}
