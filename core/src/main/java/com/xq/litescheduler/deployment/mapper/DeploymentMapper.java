package com.xq.litescheduler.deployment.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 仅查询节点和 Leader，避免将数据库事务延伸到 AMQP 调用。 */
@Mapper
public interface DeploymentMapper {
    /** 心跳和 Leader 租约均须按数据库时间严格有效。 */
    boolean isActive(@Param("nodeId") String nodeId, @Param("leaseSeconds") int leaseSeconds);
}
