package com.xq.litescheduler.benchmark.mapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 批次写入及状态校验。仅在调用方事务内执行，存储过程不自行提交。 */
@Mapper
public interface BenchmarkBatchMapper {
    /** 按批次编号幂等登记指定计划数和 UTC 首次触发时间。 */
    void register(@Param("id") String id, @Param("count") int count, @Param("cron") String cron,
                  @Param("first") LocalDateTime first);

    /** 按数值升序返回本批计划的字符串编号。 */
    List<String> listJobIds(@Param("id") String id);

    /** 与计划推进争用相同记录，递增版本阻止旧快照抢占，返回本次暂停的计划数。 */
    int pauseJobs(@Param("id") String id);

    /** 取得所有计划行锁后再以数据库时钟记录停止时间。 */
    int markStopped(@Param("id") String id);

    /** 统计本批所有尚未进入终态的执行。 */
    long countRemaining(@Param("id") String id);

    /** 持有批次锁后调用清理过程，仅删除本批明细并返回各表删除行数。 */
    Counts clean(@Param("id") String id);

    /** 按批次编号加排他锁，保证登记、停止和清理互斥。 */
    Optional<Batch> lockBatch(@Param("id") String id);

    /** 批次登记参数和 UTC 时间，未停止或未清理时对应时间为空。 */
    record Batch(int registered, String cronExpression, LocalDateTime firstFireTime,
                 LocalDateTime stoppedAt, LocalDateTime cleanedAt) {
    }

    /** 清理过程实际删除的计划、执行、尝试和消息条数。 */
    record Counts(long jobs, long executions, long attempts, long messages) {
    }
}
