package com.xq.litescheduler.job.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xq.litescheduler.job.entity.Job;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/** 管理 scheduler_job 的读写，带版本的更新与调度器共用同一校验规则。 */
@Mapper
public interface JobMapper extends BaseMapper<Job> {
    /** 仅分配本事务新建且尚未归属分片的计划，返回匹配行数。 */
    int assignShard(@Param("jobId") long jobId);

    /** 查询历史前确认计划存在，不加载无关字段。 */
    boolean existsJob(@Param("jobId") long jobId);

    /** 仅在启用控制台时检查计划是否由压测批次管理。 */
    boolean existsBenchmarkJob(@Param("jobId") long jobId);

    /** 按正整数计划编号升序读取游标之后的一页，首页游标为零。 */
    List<Job> listJobs(@Param("cursor") long cursor, @Param("limit") int limit);

    /** 按原计划编号、版本及启用状态更新字段并递增版本。受影响行数为零时业务层返回冲突。 */
    int updateIfCurrent(@Param("current") Job current, @Param("name") String name, @Param("cron") String cron,
                        @Param("next") LocalDateTime next, @Param("enabled") boolean enabled);
}
