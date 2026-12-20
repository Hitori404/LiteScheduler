package com.xq.litescheduler.job;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/** 为 API 和调度器提供同一套 MySQL 时间和上海六段 Cron 规则。 */
@Component
public class ScheduleTime {

    private final JdbcClient jdbcClient;

    /** 用传入的 JDBC 客户端读取数据库时钟。 */
    public ScheduleTime(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /** 无入参，返回数据库当前 UTC 时间，精确到秒。 */
    public LocalDateTime Now() {
        return jdbcClient.sql("SELECT UTC_TIMESTAMP()").query(LocalDateTime.class).single();
    }

    /** 按传入的上海时间六段表达式计算严格晚于当前时刻的 UTC 触发点。 */
    public LocalDateTime Next(String cronExpression) {
        String cron = cronExpression.strip();
        if (cron.split("\\s+").length != 6) {
            throw new IllegalArgumentException("Cron 必须由六个字段组成");
        }
        CronExpression expression = CronExpression.parse(cron);
        ZonedDateTime now = Now().atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of("Asia/Shanghai"));
        ZonedDateTime nextTime = expression.next(now);
        if (nextTime == null) {
            throw new IllegalArgumentException("Cron 没有未来的触发点");
        }
        return LocalDateTime.ofInstant(nextTime.toInstant(), ZoneOffset.UTC);
    }
}
