package com.xq.litescheduler;

import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardAllocator;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.scheduler.MySqlJobScheduler;
import com.xq.litescheduler.scheduler.ScheduledJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/** 在独立 MySQL 事务内模拟两台调度器的租约到期和接管，每例回滚。 */
@SpringBootTest(properties = {"litescheduler.dispatch.enabled=false", "litescheduler.background.enabled=false"})
@EnabledIfSystemProperty(named = "cluster.test.mysql", matches = "true")
@Transactional
class ClusterTests {

    @Autowired
    private JdbcClient jdbcClient;
    @Autowired
    private ClusterLeases leases;
    @Autowired
    private ShardAllocator allocator;
    @Autowired
    private MySqlJobScheduler scheduler;

    /** 同一时刻只能有一位 Leader，过期后原任期不能复用。 */
    @Test
    void ElectOnlyAfterExpiryAndRenewOnlyTheSameTerm() {
        ClusterLeases other = new ClusterLeases(jdbcClient, 16, 12);
        leases.Heartbeat();
        other.Heartbeat();
        long firstTerm = leases.Elect(0);
        assertThat(firstTerm).isPositive();
        assertThat(leases.Elect(firstTerm)).isEqualTo(firstTerm);
        assertThat(leases.Elect(firstTerm + 1)).isZero();
        assertThat(other.Elect(firstTerm)).isZero();
        jdbcClient.sql("UPDATE leader_lease SET lease_until = UTC_TIMESTAMP(6) WHERE lease_id = 1").update();
        assertThat(other.Elect(0)).isEqualTo(firstTerm + 1);
        assertThat(leases.Elect(firstTerm)).isZero();
    }

    /** 新节点最多接管两个分片，交接期间旧节点停止接单，过期前新节点不得开工。 */
    @Test
    void HandOverOnlyAfterExpiryAndFenceOldShardEpochs() {
        leases.Heartbeat();
        long term = leases.Elect(0);
        allocator.Balance(term);
        assertThat(leases.Owned()).hasSize(16);
        ShardLease first = leases.Owned().getFirst();
        assertThat(leases.Renew(first)).isTrue();
        ClusterLeases other = new ClusterLeases(jdbcClient, 2, 12);
        other.Heartbeat();
        allocator.Balance(term + 1);
        assertThat(leases.Owned()).hasSize(16);
        allocator.Balance(term);
        assertThat(leases.Owned()).hasSize(14);
        assertThat(other.Owned()).isEmpty();
        jdbcClient.sql("UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6) WHERE handing_over").update();
        allocator.Balance(term);
        assertThat(other.Owned()).hasSize(2);
        assertThat(leases.Owned()).hasSize(14);
        jdbcClient.sql("UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6)").update();
        allocator.Balance(term);
        assertThat(leases.Renew(first)).isFalse();
        assertThat(leases.LockValid(first)).isFalse();
        assertThat(leases.LockValid(leases.Owned().getFirst())).isTrue();
    }

    /** 无授权时不读取到期任务，同一进程再次接管后旧快照失效，新快照只提交一次。 */
    @Test
    void OnlyTheCurrentShardEpochCanSchedule() {
        jdbcClient.sql("""
                INSERT INTO scheduler_job (job_name, cron_expression, next_fire_time, shard_id)
                VALUES ('接管', '0 0 8 * * *', UTC_DATE() - INTERVAL 2 DAY, 9)
                """).update();
        assertThat(scheduler.FindDueJobs(5)).isEmpty();
        leases.Heartbeat();
        long term = leases.Elect(0);
        allocator.Balance(term);
        ScheduledJob stale = scheduler.FindDueJobs(5).getFirst();
        jdbcClient.sql("UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6) WHERE shard_id = 9").update();
        allocator.Balance(term);
        assertThat(scheduler.TryClaim(stale)).isEmpty();
        ScheduledJob current = scheduler.FindDueJobs(5).getFirst();
        assertThat(scheduler.TryClaim(current)).isPresent();
        assertThat(scheduler.TryClaim(current)).isEmpty();
        assertThat(scheduler.FindDueJobs(5)).isEmpty();
        assertThat(jdbcClient.sql("""
                SELECT e.shard_id FROM job_execution e JOIN job_outbox o ON o.execution_id = e.execution_id
                WHERE e.job_id = ? AND o.attempt_no = 1 AND o.status = 'PENDING'
                """).param(current.jobDefinition().jobId()).query(Integer.class).single()).isEqualTo(9);
    }
}
