package com.xq.litescheduler.benchmark.enums;

import com.xq.litescheduler.common.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

/** 调度实例内部批次接口的业务错误，保留管理网关依赖的 HTTP 状态和错误详情。 */
@Getter
@RequiredArgsConstructor
public enum BenchmarkErrorCode implements ErrorCode {
    /** 只接受标准格式的小写 UUID。 */
    INVALID_ID(2300, "运行编号必须为 UUID", HttpStatus.BAD_REQUEST),
    /** 计划规模、字段或表达式长度超限。 */
    INVALID_PARAMETERS(2301, "请提供运行编号、1 至 500 个任务和六段 Cron", HttpStatus.BAD_REQUEST),
    /** 表达式无效或无法计算触发时间。 */
    INVALID_CRON(2302, "Cron 格式错误或没有未来触发点", HttpStatus.BAD_REQUEST),
    /** 同一编号不可复用不同登记参数。 */
    REGISTRATION_CONFLICT(2303, "该运行编号已登记其他参数", HttpStatus.CONFLICT),
    /** 暂停行数与登记数不符时回滚本批变更。 */
    JOB_CONFLICT(2304, "压测计划归属或状态异常", HttpStatus.CONFLICT),
    /** 清理需要批次对应的报告凭据。 */
    INVALID_RECEIPT(2305, "缺少本批次报告的有效持久化凭据", HttpStatus.CONFLICT),
    /** 存储过程复核清理条件时拒绝操作。 */
    CLEANUP_BLOCKED(2306, "压测批次暂不可清理", HttpStatus.CONFLICT),
    /** 登记记录不存在。 */
    BATCH_NOT_FOUND(2307, "压测批次不存在", HttpStatus.NOT_FOUND);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
}
