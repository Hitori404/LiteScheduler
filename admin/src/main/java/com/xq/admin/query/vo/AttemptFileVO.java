package com.xq.admin.query.vo;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/** 仅展示允许公开的日志和产物字段，不包含对象键及存储桶。 */
@Getter
@Setter
public class AttemptFileVO {
    /** 下载路径使用的文件编号。 */
    private String fileId;
    /** 标准输出、标准错误或程序产物。 */
    private String kind;
    /** 下载展示名。 */
    private String fileName;
    /** 文件大小，单位为字节。 */
    private long sizeBytes;
    /** 纯文本日志预览，无可用预览时为空。 */
    private String preview;
    /** 日志预览是否因长度被截断。 */
    private boolean truncated;
    /** 失败尝试产生的程序产物可能不完整。 */
    private boolean incomplete;
    /** 过期时为 EXPIRED，其余情况使用原有的文件状态。 */
    private String status;
    /** UTC 文件过期时间，精确到微秒。 */
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'")
    private LocalDateTime expiresAt;
}
