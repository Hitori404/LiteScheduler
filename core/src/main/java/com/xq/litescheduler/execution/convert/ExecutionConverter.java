package com.xq.litescheduler.execution.convert;

import com.xq.litescheduler.execution.entity.Execution;
import com.xq.litescheduler.execution.vo.ExecutionVO;
import org.mapstruct.Mapper;

import java.util.List;

/** 将持久化快照转换为控制台公开字段，不转换数据库中的 UTC 时间。 */
@Mapper(componentModel = "spring")
public interface ExecutionConverter {
    /** 返回单条执行的公开快照，未安排重试时保留空时间。 */
    ExecutionVO toVO(Execution execution);

    /** 按数据库原有的执行编号倒序转换一页历史记录。 */
    List<ExecutionVO> toVOList(List<Execution> executions);
}
