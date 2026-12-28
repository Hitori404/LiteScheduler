package com.xq.litescheduler.execution.vo;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 执行尝试的对外投影，不包含执行器的投递凭证。
 *
 * @param attemptNo 尝试序号，从 1 开始
 * @param claimedAt 领取的 UTC 微秒时刻
 * @param finishedAt 结束的 UTC 微秒时刻，未结束时为空
 * @param result 尝试结果，未结束时为空
 * @param errorMessage 失败原因，无错误时为空
 * @param executorId 执行器标识
 * @param nodeId 执行节点标识，旧记录可空
 * @param exitCode 程序退出码，没有进程结果时为空
 * @param startedAt 程序实际开始的 UTC 微秒时刻，可空
 * @param endedAt 程序实际结束的 UTC 微秒时刻，可空
 */
public record AttemptVO(int attemptNo,
                        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime claimedAt,
                        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime finishedAt,
                        String result, String errorMessage, String executorId, String nodeId, Integer exitCode,
                        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime startedAt,
                        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime endedAt) {
    /** 返回从领取到结束的毫秒数，尝试未结束时为空。 */
    @JsonProperty
    public Long attemptDurationMillis() {
        return finishedAt == null ? null : Duration.between(claimedAt, finishedAt).toMillis();
    }

    /** 仅统计真实进程的运行毫秒数，缺少任何一个端点时不推算。 */
    @JsonProperty
    public Long durationMillis() {
        return startedAt == null || endedAt == null ? null : Duration.between(startedAt, endedAt).toMillis();
    }
}
