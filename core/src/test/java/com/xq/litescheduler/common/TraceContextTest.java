package com.xq.litescheduler.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证任务边界的上下文隔离与异常恢复。 */
class TraceContextTest {
    @Test
    @DisplayName("异步任务使用提交时的标识，异常和嵌套调用退出后还原线程")
    void restoresWorkerContext() {
        try (TraceContext outer = TraceContext.open()) {
            MDC.put("traceId", "request");
            Runnable task = TraceContext.wrap(() -> {
                assertThat(MDC.get("traceId")).isEqualTo("request");
                try (TraceContext nested = TraceContext.open()) {
                    MDC.put("traceId", "child");
                }
                assertThat(MDC.get("traceId")).isEqualTo("request");
                throw new IllegalStateException();
            });
            MDC.put("traceId", "worker");
            assertThatThrownBy(task::run).isInstanceOf(IllegalStateException.class);
            assertThat(MDC.get("traceId")).isEqualTo("worker");
            MDC.clear();
            assertThatThrownBy(task::run).isInstanceOf(IllegalStateException.class);
            assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
        }
    }

    @Test
    @DisplayName("入口补齐追踪号，退出后不污染调用线程")
    void assignsTraceId() {
        Map<String, String> previous = MDC.getCopyOfContextMap();
        try (TraceContext scope = TraceContext.open()) {
            assertThat(MDC.get("traceId")).isNotBlank();
        }
        assertThat(MDC.getCopyOfContextMap()).isEqualTo(previous);
    }
}
