package com.xq.litescheduler.program.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/** 记录每轮程序尝试的原卷、文件清单、投递与清理结果，不回写程序执行状态。 */
@Mapper
public interface DeliveryMapper {
    /** 在领取事务内绑定当前尝试与原卷，登记冲突时回滚本次领取。 */
    int reserve(@Param("executionId") long executionId, @Param("attemptNo") int attemptNo,
                @Param("volumeId") String volumeId);

    /** 按结束时间取最多一百个已结束且仍待收集的本卷或已确认丢卷的尝试。 */
    List<Pending> listCollectable(@Param("volumeId") String volumeId);

    /** 仅首个登记事务能关闭收集状态，返回实际更新的行数。 */
    int finishCollection(@Param("executionId") long executionId, @Param("attemptNo") int attemptNo,
                         @Param("reason") String reason);

    /** 批量写入同一尝试的非空文件清单，唯一键冲突须回滚整个登记事务。 */
    int insertFiles(@Param("entries") List<FileEntry> entries);

    /** 按到期时间和编号返回仍可投递的本卷或丢卷记录，最多 128 条。 */
    List<Delivery> listPending(@Param("volumeId") String volumeId);

    /** 登记位置异常时只标记尚未完成的文件，禁止访问或删除该对象。 */
    int markDamaged(@Param("fileId") String fileId);

    /** 仅仍未到期且待传的文件可写入核对结果，返回实际更新的行数。 */
    int updateStatus(@Param("fileId") String fileId, @Param("status") String status);

    /** 上传期间已过期的文件需重新核实对象清理，不能重新开放下载。 */
    int retryObjectCleanup(@Param("fileId") String fileId);

    /** 取最多 256 条无需继续保留本地副本的记录，未过期的损坏文件仍保留原件。 */
    List<Delivery> listLocalCleanup(@Param("volumeId") String volumeId);

    /** 原件已删除或已确认丢卷后，按文件编号登记本地清理结果。 */
    int markLocalClean(@Param("fileId") String fileId);

    /** 按数据库时钟使全部到期的文件失效，独立于对象删除结果。 */
    int expireFiles();

    /** 返回待清理对象的过期文件，最多 128 条。 */
    List<Delivery> listObjectCleanup();

    /** 删除成功后按文件编号记录对象清理结果。 */
    int markObjectClean(@Param("fileId") String fileId);

    /** 待登记的已结束尝试。进程未启动时没有退出码，投递凭证仅用于定位原卷目录。 */
    record Pending(long executionId, int attemptNo, String deliveryToken, LocalDateTime finishedAt,
                   Integer exitCode, boolean volumeLost) {
    }

    /** 清单登记行。长度以字节计，预览可空，过期时刻以实际尝试结束时间为起点。 */
    record FileEntry(String fileId, long executionId, int attemptNo, String kind, String fileName, String bucket,
                     String objectKey, long sizeBytes, String sha256, String preview, boolean truncated,
                     LocalDateTime expiresAt) {
    }

    /** 尚待投递或清理的文件，含原卷定位信息、内容校验值与 UTC 到期时间。 */
    record Delivery(String fileId, String kind, String bucket, String objectKey, String fileName, long sizeBytes,
                    String sha256, String deliveryToken, boolean volumeLost, LocalDateTime expiresAt) {
    }
}
