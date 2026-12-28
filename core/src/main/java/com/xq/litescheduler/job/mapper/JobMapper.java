package com.xq.litescheduler.job.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xq.litescheduler.api.RunSettings;
import com.xq.litescheduler.job.entity.Job;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 管理 scheduler_job 的读写，带版本的更新与调度器共用同一校验规则。 */
@Mapper
public interface JobMapper extends BaseMapper<Job> {
    /** 仅分配本事务新建且尚未归属分片的计划，返回匹配行数。 */
    int assignShard(@Param("jobId") long jobId);

    /** 查询历史前确认计划存在，不加载无关字段。 */
    boolean existsJob(@Param("jobId") long jobId);

    /** 仅在启用控制台时检查计划是否由压测批次管理。 */
    boolean existsBenchmarkJob(@Param("jobId") long jobId);

    /** 当前版本及最后一次人工变更后的版本，定时推进仅影响前者。 */
    record Revision(long version, long lastEditVersion) {
    }

    /** 共享锁校验脚本是否已核验，直到计划写入结束前保持脚本状态稳定。 */
    Optional<Long> lockReadyResource(@Param("resourceId") long resourceId);

    /** 手动执行先锁计划，以串行化同一计划的并发请求。 */
    Optional<Revision> lockRevision(@Param("jobId") long jobId);

    /** 在已锁定计划的前提下，用当前读检查该请求是否已生成执行。 */
    Optional<Long> lockManualExecution(@Param("jobId") long jobId, @Param("requestId") String requestId);

    /** 按正整数计划编号升序读取游标之后的一页，首页游标为零。 */
    List<Job> listJobs(@Param("cursor") long cursor, @Param("limit") int limit);

    /** 按原计划编号、版本及启用状态更新字段并递增版本。受影响行数为零时业务层返回冲突。 */
    int updateIfCurrent(@Param("current") Job current, @Param("name") String name, @Param("cron") String cron,
                        @Param("next") LocalDateTime next, @Param("enabled") boolean enabled,
                        @Param("settings") RunSettings settings);
}
