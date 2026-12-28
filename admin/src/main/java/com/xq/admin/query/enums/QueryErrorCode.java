package com.xq.admin.query.enums;

import com.xq.admin.common.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

/** 管理端只读查询错误，对外保留既有 HTTP 状态和提示。 */
@Getter
@RequiredArgsConstructor
public enum QueryErrorCode implements ErrorCode {
    /** 页码或页长超出范围。 */
    INVALID_PAGE(1100, "页码从 1 开始，每页 1 至 100 条记录", HttpStatus.BAD_REQUEST),
    /** 单计划历史只接收页长和游标。 */
    INVALID_HISTORY_LIMIT(1101, "每页 1 至 100 条记录", HttpStatus.BAD_REQUEST),
    /** 编号或游标不是正数。 */
    INVALID_ID(1102, "编号必须为正数", HttpStatus.BAD_REQUEST),
    /** 未找到计划，与计划存在且无历史记录区分。 */
    JOB_NOT_FOUND(1103, "计划不存在", HttpStatus.NOT_FOUND),
    /** 执行明细不存在或已删除。 */
    EXECUTION_NOT_FOUND(1104, "执行不存在或明细已清理", HttpStatus.NOT_FOUND),
    /** 时间区间为空或倒置。 */
    INVALID_WINDOW(1105, "结束时间必须晚于开始时间", HttpStatus.BAD_REQUEST),
    /** 无法按所选粒度分桶。 */
    INVALID_BUCKET(1106, "仅支持按小时或分钟汇总", HttpStatus.BAD_REQUEST),
    /** 时间桶数量超过上限。 */
    TOO_MANY_BUCKETS(1107, "时间范围过大，请缩短范围或按小时汇总", HttpStatus.BAD_REQUEST);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
}
