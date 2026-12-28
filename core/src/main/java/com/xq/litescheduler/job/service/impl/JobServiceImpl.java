package com.xq.litescheduler.job.service.impl;

import com.xq.litescheduler.common.exception.BusinessException;
import com.xq.litescheduler.job.ScheduleTime;
import com.xq.litescheduler.job.convert.JobConverter;
import com.xq.litescheduler.job.dto.JobCreateDTO;
import com.xq.litescheduler.job.dto.JobPageDTO;
import com.xq.litescheduler.job.dto.JobUpdateDTO;
import com.xq.litescheduler.job.dto.JobVersionDTO;
import com.xq.litescheduler.job.entity.Job;
import com.xq.litescheduler.job.enums.JobErrorCode;
import com.xq.litescheduler.job.mapper.JobMapper;
import com.xq.litescheduler.job.service.JobService;
import com.xq.litescheduler.job.vo.JobVO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/** 维护计划生命周期。写入和读取返回值共用一个事务，防止暴露尚未分片的计划。 */
@Service
public class JobServiceImpl implements JobService {
    private static final int MAX_TEXT_LENGTH = 128;

    private final JobMapper mapper;
    private final JobConverter converter;
    private final ScheduleTime scheduleTime;
    private final boolean consoleEnabled;

    /** 注入计划存储、转换器和数据库时钟。未启用控制台时不访问可选的压测表。 */
    public JobServiceImpl(JobMapper mapper, JobConverter converter, ScheduleTime scheduleTime,
                          @Value("${litescheduler.console.enabled:false}") boolean consoleEnabled) {
        this.mapper = mapper;
        this.converter = converter;
        this.scheduleTime = scheduleTime;
        this.consoleEnabled = consoleEnabled;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobVO createJob(JobCreateDTO request) {
        validateFields(request.jobName(), request.cronExpression());
        Job job = converter.toEntity(request, nextTime(request.cronExpression().strip()));
        mapper.insert(job);
        if (job.getJobId() == null) {
            throw new IllegalStateException("MySQL 未返回计划编号");
        }
        // 只有拿到自增主键才能计算分片。若分片配置缺失，禁止提交临时分片值 -1。
        if (mapper.assignShard(job.getJobId()) != 1) {
            throw new IllegalStateException("计划分片缺失，创建回滚");
        }
        return getJob(job.getJobId());
    }

    /** {@inheritDoc} */
    @Override
    public JobVO getJob(long jobId) {
        return converter.toVO(loadJob(jobId));
    }

    /** {@inheritDoc} */
    @Override
    public List<JobVO> listJobs(JobPageDTO page) {
        long cursor = page.cursor() == null ? 0 : page.cursor();
        return converter.toVOList(mapper.listJobs(cursor, page.limit()));
    }

    /** {@inheritDoc} */
    @Override
    public void requireJob(long jobId) {
        validateJobId(jobId);
        if (!mapper.existsJob(jobId)) {
            throw new BusinessException(JobErrorCode.JOB_NOT_FOUND);
        }
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobVO updateJob(long jobId, JobUpdateDTO request) {
        validateFields(request.jobName(), request.cronExpression());
        Job job = current(jobId, request.version());
        String cron = request.cronExpression().strip();
        LocalDateTime next = job.getNextFireTime();
        if (!cron.equals(job.getCronExpression())) {
            requireOrdinary(jobId);
            next = nextTime(cron);
        }
        return save(job, request.jobName().strip(), cron, next, job.getEnabled());
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobVO pauseJob(long jobId, JobVersionDTO request) {
        Job job = current(jobId, request.version());
        requireOrdinary(jobId);
        if (!job.getEnabled()) {
            throw new BusinessException(JobErrorCode.VERSION_CONFLICT);
        }
        return save(job, job.getJobName(), job.getCronExpression(), job.getNextFireTime(), false);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobVO resumeJob(long jobId, JobVersionDTO request) {
        Job job = current(jobId, request.version());
        requireOrdinary(jobId);
        if (job.getEnabled()) {
            throw new BusinessException(JobErrorCode.VERSION_CONFLICT);
        }
        return save(job, job.getJobName(), job.getCronExpression(), nextTime(job.getCronExpression()), true);
    }

    private void validateJobId(long jobId) {
        if (jobId <= 0) {
            throw new BusinessException(JobErrorCode.INVALID_JOB_ID);
        }
    }

    private Job loadJob(long jobId) {
        validateJobId(jobId);
        Job job = mapper.selectById(jobId);
        if (job == null) {
            throw new BusinessException(JobErrorCode.JOB_NOT_FOUND);
        }
        return job;
    }

    /** 先检查请求版本格式，再读计划；版本变化和启停冲突统一要求调用方刷新。 */
    private Job current(long jobId, Long version) {
        if (version == null || version < 0) {
            throw new BusinessException(JobErrorCode.INVALID_VERSION);
        }
        Job job = loadJob(jobId);
        if (!version.equals(job.getVersion())) {
            throw new BusinessException(JobErrorCode.VERSION_CONFLICT);
        }
        return job;
    }

    private void requireOrdinary(long jobId) {
        if (consoleEnabled && mapper.existsBenchmarkJob(jobId)) {
            throw new BusinessException(JobErrorCode.BATCH_MANAGED);
        }
    }

    /** 读取后可能发生并发调度或其他写入，最终以带原版本和启用状态的条件更新结果为准。 */
    private JobVO save(Job job, String name, String cron, LocalDateTime next, boolean enabled) {
        if (mapper.updateIfCurrent(job, name, cron, next, enabled) != 1) {
            throw new BusinessException(JobErrorCode.VERSION_CONFLICT);
        }
        return getJob(job.getJobId());
    }

    /** 按原始文本的 Unicode 码点计数，先校验名称，再校验规则，均通过后才去除首尾空白。 */
    private void validateFields(String name, String cron) {
        if (isInvalidText(name)) {
            throw new BusinessException(JobErrorCode.INVALID_NAME);
        }
        if (isInvalidText(cron)) {
            throw new BusinessException(JobErrorCode.INVALID_CRON_TEXT);
        }
    }

    private boolean isInvalidText(String text) {
        return text == null || text.isBlank() || text.codePointCount(0, text.length()) > MAX_TEXT_LENGTH;
    }

    private LocalDateTime nextTime(String cron) {
        try {
            return scheduleTime.next(cron);
        } catch (IllegalArgumentException exception) {
            throw new BusinessException(JobErrorCode.INVALID_CRON, exception);
        }
    }
}
