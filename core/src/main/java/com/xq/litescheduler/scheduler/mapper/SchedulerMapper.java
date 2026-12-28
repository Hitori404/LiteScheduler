package com.xq.litescheduler.scheduler.mapper;

import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.scheduler.ScheduledJob;
import com.xq.litescheduler.scheduler.bo.DueJob;
import com.xq.litescheduler.scheduler.bo.PendingExecution;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/** 调度启动检查与计划扫描、条件推进和执行记录写入。 */
@Mapper
public interface SchedulerMapper {
    /** 检查计划表及调度所需列存在，缺列时由数据库抛错。 */
    void checkJobColumns();

    /** 检查执行表及调度所需列存在，缺列时由数据库抛错。 */
    void checkExecutionColumns();

    /** 检查待发消息表及必要列存在，缺列时由数据库抛错。 */
    void checkOutboxColumns();

    /** 校验分片 0 至 15 和固定选主行是否齐全。 */
    boolean isClusterReady();

    /** 检查心跳、选主与分片租约相关列存在。 */
    void checkClusterColumns();

    /** 按分片授权、UTC 截止时间和复合游标读取一页到期计划，首页的两个游标参数均为空。 */
    List<DueJob> listDueJobs(@Param("shard") ShardLease shard, @Param("batchSize") int batchSize,
                             @Param("deadline") LocalDateTime deadline, @Param("cursorTime") LocalDateTime cursorTime,
                             @Param("cursorId") Long cursorId);

    /** 仅当快照仍有效且下次时间严格晚于数据库当前时间时推进计划，返回更新行数。 */
    int advance(@Param("job") ScheduledJob job, @Param("scheduledTime") LocalDateTime scheduledTime,
                @Param("nextFireTime") LocalDateTime nextFireTime);

    /** 为计划创建首次待执行记录，向参数回填自增主键。 */
    void insertExecution(PendingExecution execution);
}
