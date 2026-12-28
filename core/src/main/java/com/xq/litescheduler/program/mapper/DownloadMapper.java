package com.xq.litescheduler.program.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Optional;

/** 读取某次执行尝试的文件登记并按数据库时间核对下载资格。 */
@Mapper
public interface DownloadMapper {
    /** 私有对象位置、存储内容的校验依据及当前可用状态。 */
    record Registered(String fileName, String kind, long sizeBytes, String sha256, String bucket,
                      String objectKey, String status, boolean expired) {}

    /** 文件必须同时属于指定执行和尝试，不能仅凭文件标识跨尝试读取。 */
    Optional<Registered> find(@Param("executionId") long executionId, @Param("attemptNo") int attemptNo,
                              @Param("fileId") String fileId);

    /** 仅将原本可用且确认损坏的文件标为损坏，避免覆盖清理状态。 */
    void markDamaged(@Param("fileId") String fileId);

    /** 写出响应前再次复核下载资格，防止在取件过程中已经过期。 */
    Optional<Boolean> isReady(@Param("fileId") String fileId);
}
