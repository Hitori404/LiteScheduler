package com.xq.litescheduler.messaging;

import com.xq.litescheduler.messaging.mapper.AttemptOutboxMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 初次调度和业务重试均在各自的事务内为新尝试写入一条待发消息。 */
@Component
@RequiredArgsConstructor
public class AttemptOutbox {

    private final AttemptOutboxMapper mapper;

    /** 为执行编号 executionId 和新尝试号 attemptNo 写入 PENDING，冲突时抛错让外层回滚。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(long executionId, int attemptNo) {
        mapper.insertPending(executionId, attemptNo);
    }
}
