package com.xq.litescheduler.job.service.impl;

import com.xq.litescheduler.api.AdminAccess;
import com.xq.litescheduler.api.RunSettings;
import com.xq.litescheduler.common.exception.BusinessException;
import com.xq.litescheduler.job.ScheduleTime;
import com.xq.litescheduler.job.convert.JobConverter;
import com.xq.litescheduler.job.dto.JobCreateDTO;
import com.xq.litescheduler.job.dto.JobPageDTO;
import com.xq.litescheduler.job.dto.JobRunDTO;
import com.xq.litescheduler.job.dto.JobUpdateDTO;
import com.xq.litescheduler.job.dto.JobVersionDTO;
import com.xq.litescheduler.job.entity.Job;
import com.xq.litescheduler.job.enums.JobErrorCode;
import com.xq.litescheduler.job.mapper.JobMapper;
import com.xq.litescheduler.job.service.JobService;
import com.xq.litescheduler.job.vo.JobRunVO;
import com.xq.litescheduler.job.vo.JobVO;
import com.xq.litescheduler.scheduler.JobClaimTransaction;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 维护计划生命周期。写入和读取返回值共用一个事务，防止暴露尚未分片的计划。 */
@Service
public class JobServiceImpl implements JobService {
    private static final int MAX_TEXT_LENGTH = 128;

    private final JobMapper mapper;
    private final JobConverter converter;
    private final ScheduleTime scheduleTime;
    private final JobClaimTransaction executions;
    private final ObjectMapper json;
    private final String token;
    private final boolean consoleEnabled;

    /** 注入计划存储、转换器和数据库时钟。未启用控制台时不访问可选的压测表。 */
    public JobServiceImpl(JobMapper mapper, JobConverter converter, ScheduleTime scheduleTime,
                          JobClaimTransaction executions, ObjectMapper json, @Value("${console.token:}") String token,
                          @Value("${litescheduler.console.enabled:false}") boolean consoleEnabled) {
        this.mapper = mapper;
        this.converter = converter;
        this.scheduleTime = scheduleTime;
        this.executions = executions;
        this.json = json;
        this.token = token;
        this.consoleEnabled = consoleEnabled;
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobVO createJob(JobCreateDTO request, String supplied) {
        RunSettings settings = RunSettings.SIMULATED.apply(request.program(), json);
        checkProgram(settings, supplied);
        validateFields(request.jobName(), request.cronExpression());
        Job job = converter.toEntity(request, nextTime(request.cronExpression().strip()), settings);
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
    @Transactional(rollbackFor = Exception.class)
    public JobRunVO runNow(long jobId, JobRunDTO request, String supplied) {
        AdminAccess.require(token, supplied);
        String requestId = normalizeRequestId(request.requestId());
        validateJobId(jobId);
        JobMapper.Revision revision = mapper.lockRevision(jobId)
                .orElseThrow(() -> new BusinessException(JobErrorCode.JOB_NOT_FOUND));
        requireOrdinary(jobId);

        // 先返回已经受理的请求，再校验新请求的版本。重放不受后续编辑或定时推进影响。
        Optional<Long> previous = mapper.lockManualExecution(jobId, requestId);
        if (previous.isPresent()) {
            return new JobRunVO(previous.get().toString());
        }
        if (request.versionProvided()) {
            long seen = requireVersion(request.version());
            // 纯定时推进不改变人工编辑版本，不应使已确认的手动执行失效。
            if (seen < revision.lastEditVersion() || seen > revision.version()) {
                throw new BusinessException(JobErrorCode.VERSION_CONFLICT);
            }
        }
        return new JobRunVO(Long.toString(executions.runNow(jobId, requestId)));
    }

    /** 请求编号转为规范小写后参与唯一键比较，拒绝 UUID.fromString 接受的短格式。 */
    private String normalizeRequestId(String id) {
        if (id == null || id.length() != 36) {
            throw new BusinessException(JobErrorCode.INVALID_REQUEST_ID);
        }
        try {
            String normalized = UUID.fromString(id).toString();
            if (!normalized.equalsIgnoreCase(id)) {
                throw new BusinessException(JobErrorCode.INVALID_REQUEST_ID);
            }
            return normalized;
        } catch (IllegalArgumentException exception) {
            throw new BusinessException(JobErrorCode.INVALID_REQUEST_ID, exception);
        }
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
    public JobVO updateJob(long jobId, JobUpdateDTO request, String supplied) {
        validateFields(request.jobName(), request.cronExpression());
        Job job = current(jobId, request.version(), supplied);
        RunSettings settings = converter.toSettings(job).apply(request.program(), json);
        checkProgram(settings, supplied);
        String cron = request.cronExpression().strip();
        boolean reschedule = !cron.equals(job.getCronExpression());
        if (reschedule || settings.resourceId() != null) {
            requireOrdinary(jobId);
        }
        LocalDateTime next = reschedule ? nextTime(cron) : job.getNextFireTime();
        return save(job, request.jobName().strip(), cron, next, job.getEnabled(), settings);
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobVO pauseJob(long jobId, JobVersionDTO request, String supplied) {
        Job job = current(jobId, request.version(), supplied);
        requireOrdinary(jobId);
        if (!job.getEnabled()) {
            throw new BusinessException(JobErrorCode.VERSION_CONFLICT);
        }
        return save(job, job.getJobName(), job.getCronExpression(), job.getNextFireTime(), false, converter.toSettings(job));
    }

    /** {@inheritDoc} */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public JobVO resumeJob(long jobId, JobVersionDTO request, String supplied) {
        Job job = current(jobId, request.version(), supplied);
        RunSettings settings = converter.toSettings(job);
        checkProgram(settings, supplied);
        requireOrdinary(jobId);
        if (job.getEnabled()) {
            throw new BusinessException(JobErrorCode.VERSION_CONFLICT);
        }
        return save(job, job.getJobName(), job.getCronExpression(), nextTime(job.getCronExpression()), true, settings);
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
    private Job current(long jobId, Long version, String supplied) {
        long expected = requireVersion(version);
        Job job = loadJob(jobId);
        if (job.getResourceId() != null) {
            AdminAccess.require(token, supplied);
        }
        if (expected != job.getVersion()) {
            throw new BusinessException(JobErrorCode.VERSION_CONFLICT);
        }
        return job;
    }

    private long requireVersion(Long version) {
        if (version == null || version < 0) {
            throw new BusinessException(JobErrorCode.INVALID_VERSION);
        }
        return version;
    }

    /** 新建、修改和恢复先授权再锁脚本。暂停旧计划无需脚本仍可用。 */
    private void checkProgram(RunSettings settings, String supplied) {
        if (settings.resourceId() == null) {
            return;
        }
        AdminAccess.require(token, supplied);
        if (!consoleEnabled || mapper.lockReadyResource(settings.resourceId()).isEmpty()) {
            throw new BusinessException(JobErrorCode.RESOURCE_UNAVAILABLE);
        }
    }

    private void requireOrdinary(long jobId) {
        if (consoleEnabled && mapper.existsBenchmarkJob(jobId)) {
            throw new BusinessException(JobErrorCode.BATCH_MANAGED);
        }
    }

    /** 读取后可能发生并发调度或其他写入，最终以带原版本和启用状态的条件更新结果为准。 */
    private JobVO save(Job job, String name, String cron, LocalDateTime next, boolean enabled,
                       RunSettings settings) {
        if (mapper.updateIfCurrent(job, name, cron, next, enabled, settings) != 1) {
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
