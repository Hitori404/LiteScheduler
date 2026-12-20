package com.xq.litescheduler.messaging;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 初次调度和业务重试均在各自的事务内为新尝试写入一条待发消息。 */
@Component
public class AttemptOutbox {

    private final JdbcClient jdbcClient;

    /** 使用参与调用方事务的数据库客户端。 */
    public AttemptOutbox(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /** 为执行编号 executionId 和新尝试号 attemptNo 写入 PENDING，冲突时抛错让外层回滚。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void Enqueue(long executionId, int attemptNo) {
        jdbcClient.sql("""
                INSERT INTO job_outbox (execution_id, attempt_no, status, created_at)
                VALUES (?, ?, 'PENDING', UTC_TIMESTAMP(6))
                """).params(executionId, attemptNo).update();
    }
}
