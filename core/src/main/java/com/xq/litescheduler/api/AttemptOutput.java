package com.xq.litescheduler.api;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 管理端可见的单次尝试日志与产物，不暴露暂存卷、对象键或存储凭据。
 *
 * @param attemptNo 尝试序号，从 1 开始
 * @param collecting 是否仍在收集本次尝试的输出
 * @param reason 收集异常的可展示原因，正常时为空
 * @param files 已登记的日志和产物，未收集到时为空列表
 */
public record AttemptOutput(int attemptNo, boolean collecting, String reason, List<FileView> files) {
    /**
     * 日志或产物的公开信息。达到保留期限后立即显示为过期，无需等待物理删除。
     *
     * @param fileId 下载时使用的不透明文件编号
     * @param kind 文件类型，标准输出、标准错误或产物
     * @param fileName 可展示的文件名
     * @param sizeBytes 文件大小，单位为字节
     * @param preview 有限长度的文本预览，非日志时可空
     * @param truncated 预览是否截断
     * @param incomplete 是否来自失败尝试的产物
     * @param status 根据保留期限计算的文件状态
     * @param expiresAt 失效的 UTC 微秒时刻
     */
    public record FileView(String fileId, String kind, String fileName, long sizeBytes, String preview,
                           boolean truncated, boolean incomplete, String status,
                           @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'") LocalDateTime expiresAt) {
    }
}
