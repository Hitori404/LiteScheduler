/**
 * 任务管理负责定义任务和生成首次触发时间。
 * 按 Asia/Shanghai 时区解析 Spring 六段 Cron 表达式，触发时间按 UTC 存入数据库，精确到秒。
 */
package com.xq.litescheduler.job;
