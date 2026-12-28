package com.xq.litescheduler.job.mapper;

import org.apache.ibatis.annotations.Mapper;

import java.time.LocalDateTime;

/** 为计划管理和调度使用同一数据库时钟。 */
@Mapper
public interface ScheduleTimeMapper {
    /** 每次调用读取 MySQL 当前的整秒 UTC 时间。 */
    LocalDateTime getUtcTime();
}
