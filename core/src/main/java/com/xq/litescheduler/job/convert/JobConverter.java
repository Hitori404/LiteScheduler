package com.xq.litescheduler.job.convert;

import com.xq.litescheduler.api.RunSettings;
import com.xq.litescheduler.job.dto.JobCreateDTO;
import com.xq.litescheduler.job.entity.Job;
import com.xq.litescheduler.job.vo.JobVO;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.Named;

import java.time.LocalDateTime;
import java.util.List;

/** 新建计划不接受内部状态字段。展示已有记录时保留数据库原文及 UTC 时间。 */
@Mapper(componentModel = "spring")
public interface JobConverter {
    /** 校验通过后去除文本边界空白，写入临时分片，主键、版本和启用状态由数据库提供。 */
    @Mapping(target = "jobId", ignore = true)
    @Mapping(target = "version", ignore = true)
    @Mapping(target = "enabled", ignore = true)
    @Mapping(target = "shardId", constant = "-1")
    @Mapping(target = "jobName", source = "request.jobName", qualifiedByName = "strip")
    @Mapping(target = "cronExpression", source = "request.cronExpression", qualifiedByName = "strip")
    Job toEntity(JobCreateDTO request, LocalDateTime nextFireTime, RunSettings settings);

    /** 读取现有绑定，供局部修改、暂停和恢复时保留所有原有配置。 */
    RunSettings toSettings(Job job);

    /** 只对已校验的请求文本去除首尾空白。 */
    @Named("strip")
    default String strip(String value) {
        return value.strip();
    }

    /** 按原字段返回计划信息，排除内部调度分片。 */
    JobVO toVO(Job job);

    /** 按原顺序转换一页计划。 */
    List<JobVO> toVOList(List<Job> jobs);
}
