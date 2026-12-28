package com.xq.litescheduler.common;

import com.xq.litescheduler.benchmark.enums.BenchmarkErrorCode;
import com.xq.litescheduler.execution.enums.ExecutionErrorCode;
import com.xq.litescheduler.common.exception.ErrorCode;
import com.xq.litescheduler.job.enums.JobErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** 保证调度实例分配给各模块的错误编号不会重复。 */
class ErrorCodeTest {
    @Test
    @DisplayName("任务、执行和批次管理的错误码全局唯一")
    void codesAreUnique() {
        Stream<ErrorCode> codes = Stream.of(JobErrorCode.values(), ExecutionErrorCode.values(),
                BenchmarkErrorCode.values()).flatMap(Arrays::stream);
        assertThat(codes.map(ErrorCode::getCode)).doesNotHaveDuplicates().allMatch(code -> code >= 2000 && code < 3000);
    }
}
