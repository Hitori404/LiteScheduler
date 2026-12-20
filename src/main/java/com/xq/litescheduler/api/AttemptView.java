package com.xq.litescheduler.api;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/** 某次尝试的编号、领取和结束时刻、结果及错误，不公开内部投递凭证。 */
public record AttemptView(int attemptNo,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime claimedAt,
                          @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime finishedAt,
                          String result, String errorMessage) {
}
