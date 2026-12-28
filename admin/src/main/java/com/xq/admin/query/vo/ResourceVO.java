package com.xq.admin.query.vo;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;

/**
 * 程序资源列表项，不向浏览器暴露存储配置。
 *
 * @param resourceId 用字符串保留完整的长整型资源编号
 * @param fileName 用户上传的文件名
 * @param entryPoint 程序入口名
 * @param sizeBytes 原始字节数
 * @param status 程序准备状态
 * @param failureReason 准备失败时的提示，其余为空
 * @param createdAt UTC 登记时间，精确到秒
 */
public record ResourceVO(String resourceId, String fileName, String entryPoint, long sizeBytes,
                         String status, String failureReason,
                         @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss'Z'") LocalDateTime createdAt) {
}
