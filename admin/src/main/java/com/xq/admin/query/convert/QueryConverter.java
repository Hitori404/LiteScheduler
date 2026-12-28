package com.xq.admin.query.convert;

import com.xq.admin.query.bo.QueryScope;
import com.xq.admin.query.dto.ExecutionQueryDTO;
import com.xq.admin.query.dto.JobQueryDTO;
import com.xq.admin.query.dto.MessageQueryDTO;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** 统一转换计数和明细的筛选条件，避免 JDBC 依赖宿主机时区。 */
@Mapper(componentModel = "spring")
public interface QueryConverter {
    /** 计划列表只有批次条件，不按时间筛选。 */
    @Mapping(target = "from", ignore = true)
    @Mapping(target = "to", ignore = true)
    QueryScope toScope(JobQueryDTO query);

    /** 将执行的计划时间区间转换为数据库 UTC 时间。 */
    QueryScope toScope(ExecutionQueryDTO query);

    /** 将消息的创建时间区间转换为数据库 UTC 时间。 */
    QueryScope toScope(MessageQueryDTO query);

    /** 概览使用业务层补齐的时间范围，不限定单一批次。 */
    @Mapping(target = "batchId", ignore = true)
    QueryScope toScope(boolean includeBenchmarks, Instant from, Instant to);

    /** 空边界表示不限，非空时间统一转换为不带时区的 UTC 值。 */
    default LocalDateTime toUtc(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
