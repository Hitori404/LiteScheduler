package com.xq.litescheduler.execution.vo;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/**
 * 执行尝试的对外投影，不包含执行器的投递凭证。
 *
 * @param attemptNo 尝试序号，从 1 开始
 * @param claimedAt 领取的 UTC 微秒时刻
 * @param finishedAt 结束的 UTC 微秒时刻，未结束时为空
 * @param result 尝试结果，未结束时为空
 * @param errorMessage 失败原因，无错误时为空
 */
public record AttemptVO(int attemptNo,
                        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime claimedAt,
                        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime finishedAt,
                        String result, String errorMessage) {
}
