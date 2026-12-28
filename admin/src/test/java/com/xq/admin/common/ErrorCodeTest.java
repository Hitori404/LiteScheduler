package com.xq.admin.common;

import com.xq.admin.benchmark.enums.BenchmarkErrorCode;
import com.xq.admin.cluster.enums.ClusterErrorCode;
import com.xq.admin.common.exception.CommonErrorCode;
import com.xq.admin.common.exception.ErrorCode;
import com.xq.admin.query.enums.QueryErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** 保证管理端分配给各模块的错误编号不会重复。 */
class ErrorCodeTest {
    @Test
    @DisplayName("公共、查询、压测和集群控制的错误码全局唯一")
    void codesAreUnique() {
        Stream<ErrorCode> codes = Stream.of(CommonErrorCode.values(), QueryErrorCode.values(),
                BenchmarkErrorCode.values(), ClusterErrorCode.values()).flatMap(Arrays::stream);
        assertThat(codes.map(ErrorCode::getCode)).doesNotHaveDuplicates().allMatch(code -> code >= 1000 && code < 2000);
    }
}
