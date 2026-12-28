package com.xq.litescheduler.executor.mapper;

import com.xq.litescheduler.executor.ExecutionMessage;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 独立压测模式下记录事件和查询故障演练锁，不参与常规调度。 */
@Mapper
public interface BenchmarkEventMapper {
    /** 启动前核实压测事件表已就绪。 */
    void checkSchema();

    /** 每次查询实时检查演练连接是否仍持有命名锁。 */
    boolean isHoldRequested();

    /** 按数据库时钟追加入口事件，保留重复投递的原始记录。 */
    int insertEvent(@Param("eventType") String eventType, @Param("message") ExecutionMessage message);
}
