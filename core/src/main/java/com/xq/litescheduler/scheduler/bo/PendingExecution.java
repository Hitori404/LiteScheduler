package com.xq.litescheduler.scheduler.bo;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** 定时或手动触发的执行快照写入参数。主键由 MySQL 回填，用于同一事务中的首次消息投递。 */
@Getter
@RequiredArgsConstructor
public class PendingExecution {
    /** 写入前为空，插入成功后接收自增主键。 */
    @Setter
    private Long executionId;

    /** 当前事务已锁定的计划编号。 */
    private final long jobId;

    /** 本次计划触发时间，按 UTC 保存，手动触发时为空。 */
    private final LocalDateTime scheduledTime;

    /** 手动触发的幂等请求编号，定时触发时为空。 */
    private final String requestId;
}
