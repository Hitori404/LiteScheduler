package com.xq.admin.query.service.impl;

import com.xq.admin.common.exception.BusinessException;
import com.xq.admin.query.bo.QueryScope;
import com.xq.admin.query.bo.StatusCount;
import com.xq.admin.query.convert.QueryConverter;
import com.xq.admin.query.dto.ExecutionQueryDTO;
import com.xq.admin.query.dto.JobQueryDTO;
import com.xq.admin.query.dto.MessageQueryDTO;
import com.xq.admin.query.dto.OverviewQueryDTO;
import com.xq.admin.query.dto.ResourceQueryDTO;
import com.xq.admin.query.enums.QueryErrorCode;
import com.xq.admin.query.mapper.QueryMapper;
import com.xq.admin.query.service.QueryService;
import com.xq.admin.query.vo.AttemptOutputVO;
import com.xq.admin.query.vo.AttemptVO;
import com.xq.admin.query.vo.BucketVO;
import com.xq.admin.query.vo.ExecutionDetailVO;
import com.xq.admin.query.vo.ExecutionVO;
import com.xq.admin.query.vo.HistoryEntryVO;
import com.xq.admin.query.vo.JobVO;
import com.xq.admin.query.vo.MessageVO;
import com.xq.admin.query.vo.OverviewVO;
import com.xq.admin.query.vo.PageVO;
import com.xq.admin.query.vo.ResourceVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 在同一只读事务中读取列表总数和数据，避免并发写入导致分页总数与明细不一致。 */
@Service
@RequiredArgsConstructor
public class QueryServiceImpl implements QueryService {
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_BUCKETS = 10_080;
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final QueryMapper mapper;
    private final QueryConverter converter;

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public PageVO<ResourceVO> pageResources(ResourceQueryDTO query) {
        validateId(query.resourceId());
        long offset = offset(query.page(), query.size());
        String requestId = query.requestId() == null ? null : query.requestId().toString();
        long total = mapper.countResources(query, requestId);
        return new PageVO<>(mapper.listResources(query, requestId, offset), total, query.page(), query.size());
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public PageVO<JobVO> pageJobs(JobQueryDTO query) {
        validateId(query.jobId());
        validateId(query.resourceId());
        long offset = offset(query.page(), query.size());
        QueryScope scope = converter.toScope(query);
        long total = mapper.countJobs(scope, query);
        return new PageVO<>(mapper.listJobs(scope, query, offset), total, query.page(), query.size());
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public List<HistoryEntryVO> listHistory(long jobId, int limit, Long beforeExecutionId) {
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new BusinessException(QueryErrorCode.INVALID_HISTORY_LIMIT);
        }
        validateId(beforeExecutionId);
        validateId(jobId);
        if (!mapper.existsJob(jobId)) {
            throw new BusinessException(QueryErrorCode.JOB_NOT_FOUND);
        }
        return mapper.listHistory(jobId, limit, beforeExecutionId);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public PageVO<ExecutionVO> pageExecutions(ExecutionQueryDTO query) {
        validateWindow(query.from(), query.to());
        validateId(query.jobId());
        validateId(query.executionId());
        long offset = offset(query.page(), query.size());
        QueryScope scope = converter.toScope(query);
        long total = mapper.countExecutions(scope, query);
        return new PageVO<>(mapper.listExecutions(scope, query, offset), total, query.page(), query.size());
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public ExecutionDetailVO getExecution(long executionId) {
        validateId(executionId);
        ExecutionVO execution = mapper.getExecution(executionId)
                .orElseThrow(() -> new BusinessException(QueryErrorCode.EXECUTION_NOT_FOUND));
        List<AttemptVO> attempts = mapper.listAttempts(executionId);
        List<AttemptOutputVO> outputs = execution.resourceId() == null ? List.of()
                : mapper.listOutputs(executionId, LocalDateTime.now(ZoneOffset.UTC));
        return new ExecutionDetailVO(execution, attempts, "database", outputs);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public PageVO<MessageVO> pageMessages(MessageQueryDTO query) {
        validateWindow(query.from(), query.to());
        validateId(query.messageId());
        validateId(query.executionId());
        validateId(query.attemptNo());
        long offset = offset(query.page(), query.size());
        QueryScope scope = converter.toScope(query);
        long total = mapper.countMessages(scope, query);
        return new PageVO<>(mapper.listMessages(scope, query, offset), total, query.page(), query.size());
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public OverviewVO getOverview(OverviewQueryDTO query) {
        int seconds = switch (query.bucket()) {
            case "hour" -> 3600;
            case "minute" -> 60;
            default -> throw new BusinessException(QueryErrorCode.INVALID_BUCKET);
        };
        Instant sampledAt = Instant.now();
        Instant from = query.from() == null
                ? sampledAt.atZone(SHANGHAI).toLocalDate().atStartOfDay(SHANGHAI).toInstant() : query.from();
        Instant to = query.to() == null ? from.plus(Duration.ofDays(1)) : query.to();
        if (Duration.between(from, to).compareTo(Duration.ofSeconds((long) seconds * MAX_BUCKETS)) > 0) {
            throw new BusinessException(QueryErrorCode.TOO_MANY_BUCKETS);
        }
        validateWindow(from, to);
        QueryScope scope = converter.toScope(query.includeBenchmarks(), from, to);
        List<BucketVO> buckets = createBuckets(from, to, seconds);
        Map<String, Long> totals = zeroCounts();
        for (StatusCount row : mapper.countByBucket(scope, seconds)) {
            totals.merge(row.status(), row.amount(), Long::sum);
            buckets.get(row.slot()).statusCounts().put(row.status(), row.amount());
        }
        return new OverviewVO(sampledAt, from, to, mapper.countAllJobs(scope), mapper.countRetryWaiting(scope),
                totals, buckets, mapper.listRecentExecutions(scope));
    }

    /** 先按时间填满空桶，最后一个桶在不含的结束时刻截断，SQL 只返回有数据的桶。 */
    private List<BucketVO> createBuckets(Instant from, Instant to, int seconds) {
        List<BucketVO> buckets = new ArrayList<>();
        for (Instant start = from; start.isBefore(to); start = start.plusSeconds(seconds)) {
            Instant end = start.plusSeconds(seconds);
            buckets.add(new BucketVO(start, end.isAfter(to) ? to : end, zeroCounts()));
        }
        return buckets;
    }

    private Map<String, Long> zeroCounts() {
        return new LinkedHashMap<>(Map.of("SUCCESS", 0L, "WAITING", 0L, "RUNNING", 0L, "RETRY_WAIT", 0L,
                "CANCELLED", 0L, "FAILED", 0L));
    }

    private void validateWindow(Instant from, Instant to) {
        if (from != null && to != null && !from.isBefore(to)) {
            throw new BusinessException(QueryErrorCode.INVALID_WINDOW);
        }
    }

    private void validateId(Long id) {
        if (id != null && id <= 0) {
            throw new BusinessException(QueryErrorCode.INVALID_ID);
        }
    }

    private long offset(int page, int size) {
        if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) {
            throw new BusinessException(QueryErrorCode.INVALID_PAGE);
        }
        return (page - 1L) * size;
    }
}
