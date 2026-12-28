package com.xq.litescheduler.execution.service;

import com.xq.litescheduler.execution.dto.ExecutionRetryDTO;
import com.xq.litescheduler.execution.vo.ExecutionDetailVO;
import com.xq.litescheduler.execution.vo.ExecutionVO;
import com.xq.litescheduler.job.dto.JobPageDTO;

import java.util.List;

/** 管理已触发执行的历史和状态。执行编号必须为正，找不到资源时抛出业务异常。 */
public interface ExecutionService {
    /** 按执行编号倒序列出指定计划的历史，游标不包含在结果内，缺失计划与空历史分别处理。 */
    List<ExecutionVO> listHistory(long jobId, JobPageDTO page);

    /** 在同一事务快照中读取执行及其尝试历史，按尝试编号升序返回。 */
    ExecutionDetailVO getExecution(long executionId);

    /** 将指定等待尝试的重试时间提前到当前时刻，不新建消息或尝试，状态变化时拒绝请求。 */
    ExecutionVO retryNow(long executionId, ExecutionRetryDTO request);

    /** 取消排队或等待重试的执行，重复请求返回原取消结果，其他状态拒绝取消。 */
    ExecutionVO cancelExecution(long executionId);
}
