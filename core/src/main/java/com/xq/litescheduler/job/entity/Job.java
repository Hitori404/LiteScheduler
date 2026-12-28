package com.xq.litescheduler.job.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 仅用于管理计划的数据库读写。新建时由数据库设置启用状态、初始版本并回填主键。 */
@Getter
@Setter
@TableName("scheduler_job")
public class Job {
    /** 自增计划编号，插入前为空。 */
    @TableId(value = "job_id", type = IdType.AUTO)
    private Long jobId;
    /** 去除前后空白后的计划名称，最多 128 个码点。 */
    private String jobName;
    /** 按上海时区解释的六段 Cron。 */
    private String cronExpression;
    /** 是否启用，插入时留空使用数据库默认值。 */
    private Boolean enabled;
    /** 下次触发点，数据库使用 UTC 秒。 */
    private LocalDateTime nextFireTime;
    /** 供条件写入校验的非负版本号，插入时由数据库初始化。 */
    private Long version;
    /** 写入临时值 -1 后立即在同一事务绑定分片，查询计划无需加载内部编号。 */
    @TableField(select = false)
    private Integer shardId;
    /** 脚本编号，模拟执行为空。 */
    private Long resourceId;
    /** 已校验的程序参数 JSON 数组，模拟执行为空。 */
    private String programArguments;
    /** 程序运行超时秒数，模拟执行为空。 */
    private Integer timeoutSeconds;
    /** 包含首次执行的尝试次数上限，取值为 1 至 3。 */
    private int maxAttempts;
}
