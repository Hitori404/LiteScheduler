package com.xq.litescheduler.benchmark.service.impl;

import com.xq.litescheduler.api.AdminAccess;
import com.xq.litescheduler.benchmark.convert.BenchmarkBatchConverter;
import com.xq.litescheduler.benchmark.dto.BatchCleanupDTO;
import com.xq.litescheduler.benchmark.dto.BatchRegisterDTO;
import com.xq.litescheduler.benchmark.enums.BenchmarkErrorCode;
import com.xq.litescheduler.benchmark.mapper.BenchmarkBatchMapper;
import com.xq.litescheduler.benchmark.mapper.BenchmarkBatchMapper.Batch;
import com.xq.litescheduler.benchmark.mapper.BenchmarkBatchMapper.Counts;
import com.xq.litescheduler.benchmark.service.BenchmarkBatchService;
import com.xq.litescheduler.benchmark.vo.BatchCleanupVO;
import com.xq.litescheduler.benchmark.vo.BatchRegistrationVO;
import com.xq.litescheduler.benchmark.vo.BatchStopVO;
import com.xq.litescheduler.common.exception.BusinessException;
import com.xq.litescheduler.job.ScheduleTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.UUID;

/** 与调度器共享计划记录和事务边界。暂停、清理先锁定批次，禁止对其他批次产生副作用。 */
@Service
@ConditionalOnProperty(name = "litescheduler.console.enabled", havingValue = "true")
class BenchmarkBatchServiceImpl implements BenchmarkBatchService {
    private final BenchmarkBatchMapper mapper;
    private final BenchmarkBatchConverter converter;
    private final ScheduleTime clock;
    private final String token;

    BenchmarkBatchServiceImpl(BenchmarkBatchMapper mapper, BenchmarkBatchConverter converter, ScheduleTime clock,
                              @Value("${console.token:}") String token) {
        this.mapper = mapper;
        this.converter = converter;
        this.clock = clock;
        this.token = token;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public BatchRegistrationVO register(String provided, BatchRegisterDTO request) {
        AdminAccess.require(token, provided);
        String id = request.runId();
        checkId(id);
        Integer size = request.count();
        String cron = request.cronExpression();
        if (request.fieldCount() != 3 || size == null || size < 1 || size > 500 || cron.length() > 128) {
            throw new BusinessException(BenchmarkErrorCode.INVALID_PARAMETERS);
        }
        LocalDateTime first;
        try {
            first = clock.next(cron);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(BenchmarkErrorCode.INVALID_CRON, ex);
        }
        mapper.register(id, size, cron, first);
        Batch batch = lockBatch(id);
        if (!batch.cronExpression().equals(cron) || batch.registered() != size) {
            throw new BusinessException(BenchmarkErrorCode.REGISTRATION_CONFLICT);
        }
        return converter.registration(id, batch, mapper.listJobIds(id));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public BatchStopVO stop(String provided, String id) {
        AdminAccess.require(token, provided);
        checkId(id);
        Batch batch = lockBatch(id);
        if (batch.stoppedAt() == null) {
            // 与计划推进争用同一行锁，取得全部锁后再记录截止时间，避免遗漏已提交的执行。
            if (mapper.pauseJobs(id) != batch.registered()) {
                throw new BusinessException(BenchmarkErrorCode.JOB_CONFLICT);
            }
            mapper.markStopped(id);
            batch = lockBatch(id);
        }
        return converter.stopped(id, batch, mapper.countRemaining(id));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public BatchCleanupVO clean(String provided, String id, BatchCleanupDTO proof) {
        AdminAccess.require(token, provided);
        checkId(id);
        if (proof == null || !id.equals(proof.reportId()) || proof.receipt() == null
                || !MessageDigest.isEqual(receipt(id).getBytes(StandardCharsets.UTF_8),
                                          proof.receipt().getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(BenchmarkErrorCode.INVALID_RECEIPT);
        }
        Batch batch = lockBatch(id);
        try {
            Counts counts = mapper.clean(id);
            if (counts == null) {
                throw new EmptyResultDataAccessException(1);
            }
            return converter.cleaned(id, batch.cleanedAt() != null, counts);
        } catch (DataAccessException ex) {
            // 45000 仅用于存储过程主动报告的业务冲突，其他数据库异常仍交给调用边界处理。
            if (ex.getMostSpecificCause() instanceof SQLException sql && "45000".equals(sql.getSQLState())) {
                throw new BusinessException(BenchmarkErrorCode.CLEANUP_BLOCKED, sql.getMessage(), ex);
            }
            throw ex;
        }
    }

    private String receipt(String id) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("saved-cluster-report/" + id)
                    .getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("无法核验报告凭据", e);
        }
    }

    private void checkId(String id) {
        try {
            if (UUID.fromString(id).toString().equals(id)) {
                return;
            }
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(BenchmarkErrorCode.INVALID_ID, ex);
        }
        throw new BusinessException(BenchmarkErrorCode.INVALID_ID);
    }

    private Batch lockBatch(String id) {
        return mapper.lockBatch(id).orElseThrow(() -> new BusinessException(BenchmarkErrorCode.BATCH_NOT_FOUND));
    }
}
