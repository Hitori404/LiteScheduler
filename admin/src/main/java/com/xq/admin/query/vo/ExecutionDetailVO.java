package com.xq.admin.query.vo;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import java.util.List;

/**
 * 来自管理端数据库的一次执行和尝试明细。
 *
 * @param execution 展开到根对象的执行快照
 * @param attempts 按尝试编号升序排列的明细
 * @param source 数据来源，固定为 database
 * @param outputs 按尝试编号排序的采集结果，模拟执行时为空列表
 */
public record ExecutionDetailVO(
        @JsonUnwrapped ExecutionVO execution,
        List<AttemptVO> attempts,
        String source,
        List<AttemptOutputVO> outputs
) {
}
