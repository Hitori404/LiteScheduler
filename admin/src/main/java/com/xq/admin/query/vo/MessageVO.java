package com.xq.admin.query.vo;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/**
 * 消息列表项。只返回投递状态和关联标识，不返回领取凭证。
 *
 * @param messageId 消息编号
 * @param executionId 对应执行编号
 * @param attemptNo 对应尝试编号
 * @param status 消息投递状态
 * @param failureCount 连续发布失败次数
 * @param lastError 最近发布失败原因，可空
 * @param createdAt UTC 创建时间，精确到微秒
 * @param nextSendAt UTC 下次发送时间，无计划时为空
 * @param sentAt UTC 确认发布时间，未确认时为空
 * @param batchId 所属压测批次，普通计划为空
 */
public record MessageVO(
        long messageId,
        long executionId,
        int attemptNo,
        String status,
        long failureCount,
        String lastError,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime createdAt,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime nextSendAt,
        @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime sentAt,
        String batchId
) {
}
