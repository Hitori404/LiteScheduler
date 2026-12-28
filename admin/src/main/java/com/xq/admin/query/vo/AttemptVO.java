package com.xq.admin.query.vo;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/**
 * 尝试详情。仅包含页面展示字段，不返回投递凭据。
 *
 * @param attemptNo 尝试编号，从 1 开始
 * @param claimedAt UTC 领取时间，精确到微秒
 * @param finishedAt UTC 完成时间，仍在处理时为空
 * @param result 尝试结果，尚未完成时为空
 * @param errorMessage 失败说明，无失败时为空
 * @param executorId 领取的执行器编号
 * @param messageId 对应消息编号，无记录时为空
 */
public record AttemptVO(
        int attemptNo,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime claimedAt,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime finishedAt,
        String result,
        String errorMessage,
        String executorId,
        Long messageId
) {
}
