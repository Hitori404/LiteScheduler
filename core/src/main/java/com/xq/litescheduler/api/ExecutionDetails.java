package com.xq.litescheduler.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonUnwrapped;

import java.util.List;

/** 展开执行快照的所有字段，附上按尝试编号排序的处理历史。 */
public record ExecutionDetails(@JsonUnwrapped ExecutionView execution, List<AttemptView> attempts,
                               @JsonInclude(JsonInclude.Include.NON_EMPTY)
                               List<AttemptOutput> outputs) {
}
