package com.xq.litescheduler.common;

import org.slf4j.MDC;

import java.util.Map;
import java.util.UUID;

/** 传播本次调用的日志上下文，每个虚拟线程在退出时恢复自己的原值。 */
public final class TraceContext implements AutoCloseable {
    private final Map<String, String> previous;

    private TraceContext(Map<String, String> context) {
        previous = MDC.getCopyOfContextMap();
        install(context);
        if (MDC.get("traceId") == null) {
            MDC.put("traceId", UUID.randomUUID().toString());
        }
    }

    /** 为没有上游标识的入口分配追踪号，支持嵌套调用。 */
    public static TraceContext open() {
        return new TraceContext(MDC.getCopyOfContextMap());
    }

    /** 在提交任务时复制上下文，异常退出时也恢复工作线程的现场。 */
    public static Runnable wrap(Runnable task) {
        Map<String, String> snapshot = MDC.getCopyOfContextMap();
        return () -> {
            try (TraceContext scope = new TraceContext(snapshot)) {
                task.run();
            }
        };
    }

    /** 启动继承本次调用日志上下文的虚拟线程。 */
    public static Thread start(Runnable task) {
        return Thread.startVirtualThread(wrap(task));
    }

    /** 恢复进入作用域前的标识，避免复用线程时串入上一任务。 */
    @Override
    public void close() {
        install(previous);
    }

    private static void install(Map<String, String> context) {
        if (context == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(context);
        }
    }
}
