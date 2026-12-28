package com.xq.litescheduler.executor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/** 容器返回的进程结果，时间戳为 UTC 微秒。没有启动进程时不构造退出码。 */
public record ProgramResult(int exitCode, long startedAt, long endedAt) {
    /** 拒绝非正的启动时间以及早于启动时间的结束时间。 */
    public ProgramResult {
        if (startedAt <= 0 || endedAt < startedAt) {
            throw new IllegalArgumentException("运行时间无效");
        }
    }

    static LocalDateTime time(long micros) {
        return LocalDateTime.ofEpochSecond(micros / 1_000_000, (int) (micros % 1_000_000) * 1000, ZoneOffset.UTC);
    }
}
