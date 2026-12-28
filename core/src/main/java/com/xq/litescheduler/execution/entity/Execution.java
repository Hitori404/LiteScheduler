package com.xq.litescheduler.execution.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 管理接口使用的执行快照，仅读取展示及状态校验所需列。 */
@Getter
@Setter
@TableName("job_execution")
public class Execution {
    /** 执行主键，执行历史按此编号倒序翻页。 */
    @TableId(value = "execution_id", type = IdType.AUTO)
    private Long executionId;
    /** 生成这次执行的计划编号。 */
    private long jobId;
    /** 触发时的名称快照，不随计划改名。 */
    private String jobName;
    /** 原计划触发的 UTC 时间，精确到秒。 */
    private LocalDateTime scheduledTime;
    /** 当前执行状态，由领取、执行和恢复流程共同维护。 */
    private String status;
    /** 正整数尝试序号，从 1 开始。 */
    private int currentAttempt;
    /** 允许重试的 UTC 微秒时刻，不等待重试时为空。 */
    private LocalDateTime nextRetryTime;
}
