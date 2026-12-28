package com.xq.litescheduler.execution.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xq.litescheduler.execution.entity.Execution;
import com.xq.litescheduler.execution.vo.AttemptVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/** 读取执行快照并在锁定后维护取消及立即重试的条件更新。 */
@Mapper
public interface ExecutionManagementMapper extends BaseMapper<Execution> {
    /** 按执行编号倒序返回指定计划的一页，空游标从最新记录开始。 */
    List<Execution> listHistory(@Param("jobId") long jobId, @Param("limit") int limit,
                                @Param("cursor") Long cursor);

    /** 读取指定执行的全部尝试，按尝试号递增，排除投递凭证。 */
    List<AttemptVO> listAttempts(@Param("executionId") long executionId);

    /** 单次尝试的收集进度和可展示的原因，不包含暂存卷标识。 */
    record OutputState(int attemptNo, boolean collecting, String reason) {
    }

    /** 按尝试号归组的文件投影，排除存储位置和内部摘要。 */
    record OutputFile(int attemptNo, String fileId, String kind, String fileName, long sizeBytes, String preview,
                      boolean truncated, boolean incomplete, String status, LocalDateTime expiresAt) {
    }

    /** 读取指定执行的所有输出登记，含尚未完成收集的尝试。 */
    List<OutputState> listOutputStates(@Param("executionId") long executionId);

    /** 按同一 UTC 时刻核对过期状态，保留每次尝试的文件排序。 */
    List<OutputFile> listOutputFiles(@Param("executionId") long executionId, @Param("now") LocalDateTime now);

    /** 在当前事务内等待排他锁后读取最新执行状态，未找到时返回空值。 */
    Execution selectForUpdate(@Param("executionId") long executionId);

    /** 只将未来的重试时间提前到数据库当前时刻，已经到期时允许返回零行。 */
    int advanceRetry(@Param("executionId") long executionId);

    /** 只取消尚未领取或等待重试的执行，返回实际更新行数。 */
    int cancelPending(@Param("executionId") long executionId);
}
