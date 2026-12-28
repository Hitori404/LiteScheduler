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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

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
    void OnlyTheCurrentShardEpochCanSchedule(@Autowired PlatformTransactionManager transactions) {
        jdbcClient.sql("""
                INSERT INTO scheduler_job (job_name, cron_expression, next_fire_time, shard_id, resource_id,
                                           program_arguments, timeout_seconds, max_attempts)
                VALUES ('接管', '0 0 8 * * *', UTC_DATE() - INTERVAL 2 DAY, 9, 901, '["华 东"]', 41, 2)
                """).update();
        assertThat(scheduler.FindDueJobs(5)).isEmpty();
        leases.Heartbeat();
        long term = leases.Elect(0);
        allocator.Balance(term);
        ScheduledJob stale = scheduler.FindDueJobs(5).getFirst();
        long id = stale.jobDefinition().jobId();
        var nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        nested.executeWithoutResult(status -> {
            assertThat(scheduler.TryClaim(stale)).isPresent();
            assertThat(firstMessages(id)).isOne();
            status.setRollbackOnly();
        });
        assertThat(firstMessages(id)).isZero();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_execution WHERE job_id=?")
                .param(id).query(Integer.class).single()).isZero();
        assertThat(scheduler.FindDueJobs(5)).containsExactly(stale);
        assertThat(leases.HandOver(term, stale.shardLease())).isTrue();
        assertThat(scheduler.TryClaim(stale)).isEmpty();
        jdbcClient.sql("UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6) WHERE shard_id = 9").update();
        allocator.Balance(term);
        assertThat(scheduler.TryClaim(stale)).isEmpty();
        ScheduledJob current = scheduler.FindDueJobs(5).getFirst();
        assertThat(scheduler.TryClaim(current)).isPresent();
        assertThat(scheduler.TryClaim(current)).isEmpty();
        assertThat(scheduler.FindDueJobs(5)).isEmpty();
        assertThat(firstMessages(id)).isOne();
        assertThat(jdbcClient.sql("""
                SELECT e.shard_id FROM job_execution e JOIN job_outbox o ON o.execution_id = e.execution_id
                WHERE e.job_id = ? AND o.attempt_no = 1 AND o.status = 'PENDING'
                  AND e.resource_id=901 AND e.max_attempts=2 AND e.timeout_seconds=41
                  AND e.scheduled_time=UTC_DATE() - INTERVAL 2 DAY AND e.manual_request_id IS NULL
                  AND e.program_arguments=JSON_ARRAY('华 东')
                """).param(current.jobDefinition().jobId()).query(Integer.class).single()).isEqualTo(9);
    }

    private int firstMessages(long id) {
        return jdbcClient.sql("""
                SELECT COUNT(*) FROM job_execution JOIN job_outbox USING(execution_id)
                WHERE job_id=? AND attempt_no=1
                """).param(id).query(Integer.class).single();
    }

    /** 新增十六个排在前面的节点后，原节点仍有心跳但配额为零，必须交出全部分片。 */
    @Test
    void LiveNodeWithZeroQuotaStopsRenewing() {
        leases.Heartbeat();
        long term = leases.Elect(0);
        allocator.Balance(term);
        assertThat(leases.Owned()).hasSize(16);
        // 用固定编号让新增节点的排序均早于本进程的随机 UUID。
        for (int index = 0; index < 16; index++) {
            jdbcClient.sql("""
                    INSERT INTO scheduler_node (node_id, heartbeat_at, capacity) VALUES (?, UTC_TIMESTAMP(6), 1)
                    """).param("00000000-0000-0000-0000-%012d".formatted(index)).update();
        }
        allocator.Balance(term);
        assertThat(leases.Owned()).isEmpty();
    }

    /** 用独立数据源连接占住节点容量，续租和增加分片都应跳过，不能读取未提交的空位。 */
    @Test
    void CapacityChangesExcludeRenewalAndNewAssignments(@Autowired DataSource dataSource) throws SQLException {
        long term = leases.Elect(0);
        jdbcClient.sql("""
                UPDATE scheduler_shard SET owner_id = ?, epoch = 1, lease_until = UTC_TIMESTAMP(6) + INTERVAL 1 MINUTE
                WHERE shard_id = 0
                """).param(leases.NodeId()).update();
        ShardLease shard = leases.Owned().getFirst();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO scheduler_node (node_id, heartbeat_at, capacity) VALUES (?, UTC_TIMESTAMP(6), 1)
                    """)) {
                statement.setString(1, leases.NodeId());
                statement.executeUpdate();
                assertThat(leases.Renew(shard)).isFalse();
                assertThat(leases.Assign(term, 1, leases.NodeId())).isFalse();
            } finally {
                connection.rollback();
            }
        }
        leases.Heartbeat();
        assertThat(leases.Renew(shard)).isTrue();
    }
}
