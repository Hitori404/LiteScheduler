package com.xq.litescheduler.api;

import com.xq.litescheduler.job.dto.JobCreateDTO;
import com.xq.litescheduler.job.dto.JobPageDTO;
import com.xq.litescheduler.job.dto.JobRunDTO;
import com.xq.litescheduler.job.dto.JobUpdateDTO;
import com.xq.litescheduler.job.dto.JobVersionDTO;
import com.xq.litescheduler.job.service.JobService;
import com.xq.litescheduler.job.vo.JobRunVO;
import com.xq.litescheduler.job.vo.JobVO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 计划管理的 HTTP 入口，保留控制台所依赖的顶层对象、数组和错误响应。 */
@RestController
@RequestMapping("/jobs")
@RequiredArgsConstructor
public class JobApi {
    private final JobService jobs;

    /** 按名称和六段 Cron 创建计划，成功返回 201 和已分片的初始版本。 */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public JobVO createJob(@Valid @RequestBody JobCreateDTO request,
                             @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        return jobs.createJob(request, supplied);
    }

    /** 管理端手动触发计划，重复提交相同请求编号返回原执行，计划停用时也可执行。 */
    @PostMapping("/{jobId}/run-now")
    public JobRunVO runNow(@PathVariable long jobId, @Valid @RequestBody JobRunDTO request,
                           @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        return jobs.runNow(jobId, request, supplied);
    }

    /** 按正整数编号查询计划，编号无效返回 400，不存在返回 404。 */
    @GetMapping("/{jobId}")
    public JobVO getJob(@PathVariable long jobId) {
        return jobs.getJob(jobId);
    }

    /** 返回上页末项编号之后的计划，按编号升序排列，页长 1 至 100，默认 20。 */
    @GetMapping
    public List<JobVO> listJobs(@RequestParam(defaultValue = "20") int limit,
                                @RequestParam(required = false) Long afterJobId) {
        return jobs.listJobs(new JobPageDTO(limit, afterJobId));
    }

    /** 更新指定版本的名称和触发规则，返回新计划。版本冲突时返回 409。 */
    @PutMapping("/{jobId}")
    public JobVO updateJob(@PathVariable long jobId, @Valid @RequestBody JobUpdateDTO request,
                             @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        return jobs.updateJob(jobId, request, supplied);
    }

    /** 暂停指定版本的启用计划，返回保留原计划时间的新版本。 */
    @PostMapping("/{jobId}/pause")
    public JobVO pauseJob(@PathVariable long jobId, @Valid @RequestBody JobVersionDTO request,
                             @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        return jobs.pauseJob(jobId, request, supplied);
    }

    /** 恢复指定版本的停用计划，返回重新计算触发时间后的新版本。 */
    @PostMapping("/{jobId}/resume")
    public JobVO resumeJob(@PathVariable long jobId, @Valid @RequestBody JobVersionDTO request,
                             @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        return jobs.resumeJob(jobId, request, supplied);
    }
}
