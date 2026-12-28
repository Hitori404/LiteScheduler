package com.xq.litescheduler.program.service;

import com.xq.litescheduler.program.ScriptUpload;

import java.io.IOException;
import java.util.UUID;

/** 日志和产物下载的归属、有效期及完整性检查。 */
public interface DownloadService {
    /** 返回已核验的本地临时文件，由调用方关闭。文件过期、不可用或内容不符时拒绝下载。 */
    ScriptUpload download(long executionId, int attemptNo, UUID fileId) throws IOException;
}
