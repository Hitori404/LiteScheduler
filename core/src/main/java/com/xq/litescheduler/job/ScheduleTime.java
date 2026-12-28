package com.xq.litescheduler.job;

import com.xq.litescheduler.job.mapper.ScheduleTimeMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/** 为 API 和调度器提供同一套 MySQL 时间和上海六段 Cron 规则。 */
@Component
@RequiredArgsConstructor
public class ScheduleTime {

    private final ScheduleTimeMapper mapper;

    /** 无入参，返回数据库当前 UTC 时间，精确到秒。 */
    public LocalDateTime now() {
        return mapper.getUtcTime();
    }

    /** 按传入的上海时间六段表达式计算严格晚于当前时刻的 UTC 触发点。 */
    public LocalDateTime next(String cronExpression) {
        String cron = cronExpression.strip();
        if (cron.split("\\s+").length != 6) {
            throw new IllegalArgumentException("Cron 必须由六个字段组成");
        }
        CronExpression expression = CronExpression.parse(cron);
        ZonedDateTime now = now().atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of("Asia/Shanghai"));
        ZonedDateTime nextTime = expression.next(now);
        if (nextTime == null) {
            throw new IllegalArgumentException("Cron 没有未来的触发点");
        }
        return LocalDateTime.ofInstant(nextTime.toInstant(), ZoneOffset.UTC);
    }
}
