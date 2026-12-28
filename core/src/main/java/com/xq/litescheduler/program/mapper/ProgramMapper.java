package com.xq.litescheduler.program.mapper;

import com.xq.litescheduler.program.ScriptUpload;
import com.xq.litescheduler.program.vo.ProgramResourceVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.Optional;

/** 脚本登记和校验的短操作，不在对象存储访问期间占用数据库连接。 */
@Mapper
public interface ProgramMapper {
    /** 同一请求的文件标识、固定存储位置和防止迟到结果覆盖的校验版本。 */
    record Registration(String fileName, long sizeBytes, String sha256, String bucket, String objectKey,
                        long verificationVersion) {}

    /** 运行前需要复核的就绪脚本信息。 */
    record Source(String requestId, String fileName, String entryPoint, long sizeBytes, String sha256,
                  String bucket, String objectKey) {}

    /** 仅查找已就绪的脚本。 */
    Optional<Source> findReady(@Param("resourceId") long resourceId);

    /** 按幂等请求编号读取原登记。 */
    Optional<Registration> find(@Param("requestId") String requestId);

    /** 登记唯一的请求与对象位置，并发重复时由唯一键拒绝。 */
    void reserve(@Param("script") ScriptUpload script, @Param("bucket") String bucket,
                 @Param("key") String key, @Param("createdAt") LocalDateTime createdAt);

    /** 校验成功后清除失败信息并推进版本。 */
    void markReady(@Param("requestId") String requestId);

    /** 只在校验版本未变时写入失败，临时不可达不撤销已验证的成功。 */
    void markFailed(@Param("requestId") String requestId, @Param("version") long version,
                    @Param("reason") String reason, @Param("confirmed") boolean confirmed);

    /** 返回并发校验后的实际登记状态。 */
    ProgramResourceVO getResource(@Param("requestId") String requestId);
}
