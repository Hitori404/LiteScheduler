package com.xq.litescheduler.api;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Duration;
import java.time.LocalDateTime;

/** 某次尝试的编号、领取和结束时刻、结果及错误，不公开内部投递凭证。 */
public record AttemptView(int attemptNo,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime claimedAt,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime finishedAt,
                          String result, String errorMessage, String executorId, String nodeId, Integer exitCode,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime startedAt,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime endedAt) {
    @JsonProperty
    public Long attemptDurationMillis() {
        return finishedAt == null ? null : Duration.between(claimedAt, finishedAt).toMillis();
    }

    @JsonProperty
    public Long durationMillis() {
        return startedAt == null || endedAt == null ? null : Duration.between(startedAt, endedAt).toMillis();
    }
}
