package com.xq.litescheduler.benchmark.convert;

import com.xq.litescheduler.benchmark.mapper.BenchmarkBatchMapper.Batch;
import com.xq.litescheduler.benchmark.mapper.BenchmarkBatchMapper.Counts;
import com.xq.litescheduler.benchmark.vo.BatchCleanupVO;
import com.xq.litescheduler.benchmark.vo.BatchRegistrationVO;
import com.xq.litescheduler.benchmark.vo.BatchStopVO;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.ReportingPolicy;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

/** 将受锁保护的批次状态映射为管理接口回执，所有数据库时间按 UTC 解释。 */
@Mapper(componentModel = "spring", unmappedTargetPolicy = ReportingPolicy.ERROR)
public interface BenchmarkBatchConverter {
    /** 登记回执保留既有首次触发时间，即使本次是重复登记。 */
    @Mapping(target = "stopped", expression = "java(batch.stoppedAt() != null)")
    @Mapping(target = "cleaned", expression = "java(batch.cleanedAt() != null)")
    BatchRegistrationVO registration(String batchId, Batch batch, List<String> jobIds);

    /** 暂停回执使用最初登记数和锁后复核的停止时间。 */
    @Mapping(target = "paused", source = "batch.registered")
    @Mapping(target = "stopped", constant = "true")
    @Mapping(target = "cleaned", expression = "java(batch.cleanedAt() != null)")
    BatchStopVO stopped(String batchId, Batch batch, long remaining);

    /** 报告编号等于批次编号，重复清理标志取自调用存储过程之前的状态。 */
    @Mapping(target = "reportId", source = "batchId")
    @Mapping(target = "batchId", source = "batchId")
    @Mapping(target = "cleaned", constant = "true")
    @Mapping(target = "counts", source = "counts")
    BatchCleanupVO cleaned(String batchId, boolean alreadyCleaned, Counts counts);

    /** MySQL DATETIME 不含偏移量，禁止套用服务器默认时区。 */
    default Instant toInstant(LocalDateTime time) {
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }
}
