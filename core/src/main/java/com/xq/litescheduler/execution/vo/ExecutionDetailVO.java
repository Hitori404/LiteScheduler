package com.xq.litescheduler.execution.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.xq.litescheduler.api.AttemptOutput;

import java.util.List;

/**
 * 执行详情，保留既有协议中与尝试列表同级的执行字段。
 *
 * @param execution 同一事务读取的执行快照
 * @param attempts 按尝试编号递增的历史，尚未领取时为空列表
 * @param outputs 管理端有权查看的程序输出，没有授权或内容为空时不序列化此字段
 */
public record ExecutionDetailVO(@JsonUnwrapped ExecutionVO execution, List<AttemptVO> attempts,
                                @JsonInclude(JsonInclude.Include.NON_EMPTY) List<AttemptOutput> outputs) {
}
