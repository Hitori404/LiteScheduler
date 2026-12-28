package com.xq.admin.benchmark.enums;

import com.xq.admin.common.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

/** 控制台压测与报告错误，既有接口仍以原 HTTP 状态和 detail 返回。 */
@Getter
@RequiredArgsConstructor
public enum BenchmarkErrorCode implements ErrorCode {
    /** 禁止在未知项目中启动压测或读取报告。 */
    PROJECT_UNAVAILABLE(1200, "尚未配置演示项目，压测不可用", HttpStatus.SERVICE_UNAVAILABLE),
    /** 同一模式同时只允许一场压测。 */
    ALREADY_RUNNING(1201, "正在压测", HttpStatus.CONFLICT),
    /** 当前集群要求有后续触发时间的六段 Cron。 */
    INVALID_CRON(1202, "请提供有效的六段 Cron 和任务数", HttpStatus.BAD_REQUEST),
    /** 模式或参数集合不合法。 */
    INVALID_PARAMETERS(1203, "请核对压测模式和参数，分发间隔限 1 至 10 档", HttpStatus.BAD_REQUEST),
    /** 取值范围按具体参数和模式决定。 */
    INVALID_SCALE(1204, "压测规模参数必须是正整数", HttpStatus.BAD_REQUEST),
    /** 过短的超时或重复的间隔会使实验无效。 */
    INVALID_INTERVAL(1205, "超时至少比到期窗口多两秒，间隔不能重复", HttpStatus.BAD_REQUEST),
    /** 查询范围或分页无效。 */
    INVALID_FILTER(1206, "报告筛选或分页参数错误", HttpStatus.BAD_REQUEST),
    /** 磁盘上尚无对应记录。 */
    REPORT_NOT_FOUND(1207, "没有此压测记录", HttpStatus.NOT_FOUND),
    /** 记录不包含完整、匹配的终态信息。 */
    REPORT_INCOMPLETE(1208, "压测报告不完整", HttpStatus.CONFLICT),
    /** 读取报告或检查点失败。 */
    REPORT_READ_FAILED(1209, "压测记录无法读取", HttpStatus.SERVICE_UNAVAILABLE),
    /** 写入或原子替换报告失败。 */
    REPORT_WRITE_FAILED(1210, "压测记录保存失败", HttpStatus.SERVICE_UNAVAILABLE),
    /** 无法遍历报告目录。 */
    REPORT_LIST_FAILED(1211, "报告目录无法读取", HttpStatus.SERVICE_UNAVAILABLE),
    /** 只有经核实的集群报告才允许清理。 */
    CLEANUP_BLOCKED(1212, "尚未核实本批次报告", HttpStatus.CONFLICT);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
}
