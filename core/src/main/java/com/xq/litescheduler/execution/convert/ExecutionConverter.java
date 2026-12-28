package com.xq.litescheduler.execution.convert;

import com.xq.litescheduler.api.AttemptOutput;
import com.xq.litescheduler.execution.entity.Execution;
import com.xq.litescheduler.execution.mapper.ExecutionManagementMapper;
import com.xq.litescheduler.execution.vo.ExecutionVO;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.Named;

import java.time.LocalDateTime;
import java.util.List;

/** 将持久化快照转换为控制台公开字段，不转换数据库中的 UTC 时间。 */
@Mapper(componentModel = "spring")
public interface ExecutionConverter {
    /** 返回单条执行的公开快照，未安排重试时保留空时间。 */
    @Mapping(target = "triggeredAt", source = "execution", qualifiedByName = "triggeredAt")
    ExecutionVO toVO(Execution execution);

    /** 手动执行没有原计划时间，兼容现有接口，返回该执行的创建时间。 */
    @Named("triggeredAt")
    default LocalDateTime triggeredAt(Execution execution) {
        return execution.getScheduledTime() == null ? execution.getCreatedAt() : execution.getScheduledTime();
    }

    /** 去除用于分组的尝试编号，保留对外展示的文件字段。 */
    AttemptOutput.FileView toFileView(ExecutionManagementMapper.OutputFile file);

    /** 按数据库原有的执行编号倒序转换一页历史记录。 */
    List<ExecutionVO> toVOList(List<Execution> executions);
}
