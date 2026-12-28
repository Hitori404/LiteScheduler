package com.xq.litescheduler.job.service;

import com.xq.litescheduler.job.dto.JobCreateDTO;
import com.xq.litescheduler.job.dto.JobPageDTO;
import com.xq.litescheduler.job.dto.JobRunDTO;
import com.xq.litescheduler.job.dto.JobUpdateDTO;
import com.xq.litescheduler.job.dto.JobVersionDTO;
import com.xq.litescheduler.job.vo.JobRunVO;
import com.xq.litescheduler.job.vo.JobVO;

import java.util.List;

/** 计划管理契约。写入时版本或状态已变化则拒绝请求，调用方须重新读取计划。 */
public interface JobService {
    /** 校验名称及上海时间 Cron，创建启用计划并分配分片。分片缺失时回滚整个创建事务。 */
    JobVO createJob(JobCreateDTO request, String supplied);

    /** 验证管理令牌和请求标识，返回新建或已存在的执行编号，手动触发不推进定时计划。 */
    JobRunVO runNow(long jobId, JobRunDTO request, String supplied);

    /** 按正整数编号查询计划，编号无效或计划不存在时抛出业务异常。 */
    JobVO getJob(long jobId);

    /** 返回指定游标之后按计划编号升序排列的一页，首页游标为空。 */
    List<JobVO> listJobs(JobPageDTO page);

    /** 校验计划编号及其存在性，供查询执行历史时区分计划不存在与空历史。 */
    void requireJob(long jobId);

    /** 按已读取的版本修改名称和规则。保留启停状态，仅规则变化时重算下次触发点。 */
    JobVO updateJob(long jobId, JobUpdateDTO request, String supplied);

    /** 暂停指定版本的已启用计划，保留原触发点，返回递增版本后的计划。 */
    JobVO pauseJob(long jobId, JobVersionDTO request, String supplied);

    /** 恢复指定版本的停用计划，从数据库当前时间重新计算触发点并返回新版本。 */
    JobVO resumeJob(long jobId, JobVersionDTO request, String supplied);
}
