package com.xq.litescheduler.execution.service.impl;

import com.xq.litescheduler.common.exception.BusinessException;
import com.xq.litescheduler.execution.BusinessRetry;
import com.xq.litescheduler.execution.convert.ExecutionConverter;
import com.xq.litescheduler.execution.dto.ExecutionRetryDTO;
import com.xq.litescheduler.execution.entity.Execution;
import com.xq.litescheduler.execution.enums.ExecutionErrorCode;
import com.xq.litescheduler.execution.mapper.ExecutionManagementMapper;
import com.xq.litescheduler.execution.service.ExecutionService;
import com.xq.litescheduler.execution.vo.ExecutionDetailVO;
import com.xq.litescheduler.execution.vo.ExecutionVO;
import com.xq.litescheduler.job.dto.JobPageDTO;
import com.xq.litescheduler.job.service.JobService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/** 在同一事务锁定执行、复核状态和写回结果。尝试递增和新消息仍由恢复控制器负责。 */
@Service
@RequiredArgsConstructor
public class ExecutionServiceImpl implements ExecutionService {
    private static final String CANCELLED = "CANCELLED";

    private final JobService jobs;
    private final ExecutionManagementMapper mapper;
    private final ExecutionConverter converter;

    /** {@inheritDoc} */
    @Override
    public List<ExecutionVO> listHistory(long jobId, JobPageDTO page) {
        jobs.requireJob(jobId);
        return converter.toVOList(mapper.listHistory(jobId, page.limit(), page.cursor()));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public ExecutionDetailVO getExecution(long executionId) {
        ExecutionVO execution = converter.toVO(read(executionId, false));
        return new ExecutionDetailVO(execution, mapper.listAttempts(executionId));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ExecutionVO retryNow(long executionId, ExecutionRetryDTO request) {
        Integer expected = request.expectedAttempt();
        if (expected == null || expected < 1) {
            throw new BusinessException(ExecutionErrorCode.INVALID_ATTEMPT);
        }
        Execution current = read(executionId, true);
        if (current.getCurrentAttempt() != expected || BusinessRetry.nextAttempt(
                current.getStatus(), current.getCurrentAttempt(), current.getNextRetryTime()).isEmpty()) {
            throw new BusinessException(ExecutionErrorCode.RETRY_CONFLICT);
        }
        // 已经到期时影响零行也是成功，幂等请求必须保留首次提前后的时间。
        mapper.advanceRetry(executionId);
        return converter.toVO(read(executionId, false));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ExecutionVO cancelExecution(long executionId) {
        Execution execution = read(executionId, true);
        if (CANCELLED.equals(execution.getStatus())) {
            return converter.toVO(execution);
        }
        if (mapper.cancelPending(executionId) != 1) {
            throw new BusinessException(ExecutionErrorCode.CANCEL_CONFLICT);
        }
        return converter.toVO(read(executionId, false));
    }

    /** 取消和立即重试需要等在途事务释放锁后复核最新状态，普通详情查询只读快照。 */
    private Execution read(long executionId, boolean lock) {
        if (executionId <= 0) {
            throw new BusinessException(ExecutionErrorCode.INVALID_ID);
        }
        Execution execution = lock ? mapper.selectForUpdate(executionId) : mapper.selectById(executionId);
        if (execution == null) {
            throw new BusinessException(ExecutionErrorCode.EXECUTION_NOT_FOUND);
        }
        return execution;
    }
}
