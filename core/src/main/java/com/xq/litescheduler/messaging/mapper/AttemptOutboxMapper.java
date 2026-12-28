package com.xq.litescheduler.messaging.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 在调用方事务中写入新尝试的待发消息。 */
@Mapper
public interface AttemptOutboxMapper {
    /** 用执行编号和正整数尝试编号插入待发消息，重复插入时由唯一键拒绝并向外抛错。 */
    void insertPending(@Param("executionId") long executionId, @Param("attemptNo") int attemptNo);
}
