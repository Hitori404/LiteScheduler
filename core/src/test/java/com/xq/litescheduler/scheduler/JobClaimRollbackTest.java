package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.job.JobDefinition;
import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.messaging.AttemptOutbox;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 不使用测试外层事务，检查真实 MySQL 在领取方法退出后的提交状态。 */
@SpringBootTest(properties = {"litescheduler.dispatch.enabled=false", "litescheduler.background.enabled=false"})
@EnabledIfSystemProperty(named = "cluster.test.mysql", matches = "true")
class JobClaimRollbackTest {
    @MockitoBean
    private ClusterLeases leases;
    @MockitoBean
    private AttemptOutbox outbox;

    @Test
    @DisplayName("首次待发消息写入失败时，撤销计划推进和本轮执行记录")
    void rollsBackExecutionAndSchedule(@Autowired JobClaimTransaction transaction, @Autowired JdbcClient jdbc) {
        String name = "回滚-" + UUID.randomUUID();
        String cron = "0 0 8 * * *";
        LocalDateTime due = LocalDateTime.of(2000, 1, 1, 0, 0);
        jdbc.sql("""
                INSERT INTO scheduler_job (job_name, cron_expression, next_fire_time, shard_id)
                VALUES (?, ?, ?, 3)
                """).params(name, cron, due).update();
        long id = jdbc.sql("SELECT job_id FROM scheduler_job WHERE job_name = ?").param(name).query(Long.class).single();
        try {
            ShardLease shard = new ShardLease(3, 1, "test");
            ScheduledJob job = new ScheduledJob(new JobDefinition(id, name, cron), due.toInstant(ZoneOffset.UTC),
                    0, shard);
            when(leases.lockValid(shard)).thenReturn(true);
            doThrow(new DataAccessResourceFailureException("首次入队失败")).when(outbox).enqueue(anyLong(), eq(1));

            assertThatThrownBy(() -> transaction.claim(job, LocalDateTime.of(2099, 1, 1, 0, 0)))
                    .isInstanceOf(DataAccessResourceFailureException.class).hasMessage("首次入队失败");

            verify(outbox).enqueue(anyLong(), eq(1));
            assertThat(jdbc.sql("SELECT COUNT(*) FROM job_execution WHERE job_id = ?")
                    .param(id).query(Long.class).single()).isZero();
            assertThat(jdbc.sql("SELECT version FROM scheduler_job WHERE job_id = ?")
                    .param(id).query(Long.class).single()).isZero();
            assertThat(jdbc.sql("SELECT next_fire_time FROM scheduler_job WHERE job_id = ?")
                    .param(id).query(LocalDateTime.class).single()).isEqualTo(due);
        } finally {
            jdbc.sql("DELETE FROM job_execution WHERE job_id = ?").param(id).update();
            jdbc.sql("DELETE FROM scheduler_job WHERE job_id = ?").param(id).update();
        }
    }
}
