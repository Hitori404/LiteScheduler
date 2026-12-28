package com.xq.litescheduler;

import com.xq.litescheduler.leader.ClusterLeases;
import com.xq.litescheduler.leader.ShardAllocator;
import com.xq.litescheduler.leader.ShardLease;
import com.xq.litescheduler.leader.mapper.ClusterLeaseMapper;
import com.xq.litescheduler.scheduler.MySqlJobScheduler;
import com.xq.litescheduler.scheduler.ScheduledJob;
import org.junit.jupiter.api.DisplayName;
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
@SpringBootTest(properties = {"litescheduler.dispatch.enabled=false", "litescheduler.background.enabled=false",
        "litescheduler.scheduler.batch-size=1"})
@EnabledIfSystemProperty(named = "cluster.test.mysql", matches = "true")
@Transactional
class ClusterTests {

    private final JdbcClient jdbcClient;
    private final ClusterLeases leases;
    private final ShardAllocator allocator;
    private final MySqlJobScheduler scheduler;
    private final ClusterLeaseMapper mapper;

    @Autowired
    ClusterTests(JdbcClient jdbcClient, ClusterLeases leases, ShardAllocator allocator, MySqlJobScheduler scheduler,
                 ClusterLeaseMapper mapper) {
        this.jdbcClient = jdbcClient;
        this.leases = leases;
        this.allocator = allocator;
        this.scheduler = scheduler;
        this.mapper = mapper;
    }

    @DisplayName("同一时刻只能有一位 Leader，过期后原任期不能复用")
    @Test
    void electOnlyAfterExpiryAndRenewOnlyTheSameTerm() {
        ClusterLeases other = new ClusterLeases(mapper, 16, 12);
        leases.heartbeat();
        other.heartbeat();
        long firstTerm = leases.elect(0);
        assertThat(firstTerm).isPositive();
        assertThat(leases.elect(firstTerm)).isEqualTo(firstTerm);
        assertThat(leases.elect(firstTerm + 1)).isZero();
        assertThat(other.elect(firstTerm)).isZero();
        jdbcClient.sql("UPDATE leader_lease SET lease_until = UTC_TIMESTAMP(6) WHERE lease_id = 1").update();
        assertThat(other.elect(0)).isEqualTo(firstTerm + 1);
        assertThat(leases.elect(firstTerm)).isZero();
    }

    @DisplayName("交接期间旧节点停止接单，新节点在租约到期后按配额接管")
    @Test
    void handOverOnlyAfterExpiryAndFenceOldShardEpochs() {
        leases.heartbeat();
        long term = leases.elect(0);
        allocator.balance(term);
        assertThat(leases.owned()).hasSize(16);
        ShardLease first = leases.owned().getFirst();
        assertThat(leases.renew(first)).isTrue();
        ClusterLeases other = new ClusterLeases(mapper, 2, 12);
        other.heartbeat();
        allocator.balance(term + 1);
        assertThat(leases.owned()).hasSize(16);
        allocator.balance(term);
        assertThat(leases.owned()).hasSize(14);
        assertThat(other.owned()).isEmpty();
        jdbcClient.sql("UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6) WHERE handing_over").update();
        allocator.balance(term);
        assertThat(other.owned()).hasSize(2);
        assertThat(leases.owned()).hasSize(14);
        jdbcClient.sql("UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6)").update();
        allocator.balance(term);
        assertThat(leases.renew(first)).isFalse();
        assertThat(leases.lockValid(first)).isFalse();
        assertThat(leases.lockValid(leases.owned().getFirst())).isTrue();
    }

    @DisplayName("同一事务重复检查分片时仍能观察到数据库中的租约到期")
    @Test
    void rechecksLockedLeaseAfterItExpiresInTheSameTransaction() {
        leases.heartbeat();
        allocator.balance(leases.elect(0));
        ShardLease shard = leases.owned().getFirst();
        assertThat(leases.lockValid(shard)).isTrue();
        // 绕过 Mapper 更新，保证本次复核不会因 Mapper 写操作自动清缓存而误通过。
        jdbcClient.sql("UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6) WHERE shard_id = ?")
                .param(shard.shardId()).update();
        assertThat(leases.lockValid(shard)).isFalse();
        assertThat(leases.owned()).doesNotContain(shard);
    }

    @DisplayName("无授权不读取到期任务，重新接管后旧快照失效，新快照只提交一次")
    @Test
    void onlyTheCurrentShardEpochCanSchedule(@Autowired PlatformTransactionManager transactions) {
        jdbcClient.sql("""
                INSERT INTO scheduler_job (job_name, cron_expression, next_fire_time, shard_id, resource_id,
                                           program_arguments, timeout_seconds, max_attempts)
                VALUES ('接管', '0 0 8 * * *', UTC_DATE() - INTERVAL 2 DAY, 9, 901, '["华 东"]', 41, 2)
                """).update();
        assertThat(scheduler.findDueJobs(5)).isEmpty();
        leases.heartbeat();
        long term = leases.elect(0);
        allocator.balance(term);
        ScheduledJob stale = scheduler.findDueJobs(5).getFirst();
        long id = stale.jobDefinition().jobId();
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        nested.executeWithoutResult(status -> {
            assertThat(scheduler.tryClaim(stale)).isPresent();
            assertThat(firstMessages(id)).isOne();
            status.setRollbackOnly();
        });
        assertThat(firstMessages(id)).isZero();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM job_execution WHERE job_id=?")
                .param(id).query(Integer.class).single()).isZero();
        assertThat(scheduler.findDueJobs(5)).containsExactly(stale);
        assertThat(leases.handOver(term, stale.shardLease())).isTrue();
        assertThat(scheduler.tryClaim(stale)).isEmpty();
        jdbcClient.sql("UPDATE scheduler_shard SET lease_until = UTC_TIMESTAMP(6) WHERE shard_id = 9").update();
        allocator.balance(term);
        assertThat(scheduler.tryClaim(stale)).isEmpty();
        ScheduledJob current = scheduler.findDueJobs(5).getFirst();
        assertThat(scheduler.tryClaim(current)).isPresent();
        assertThat(scheduler.tryClaim(current)).isEmpty();
        assertThat(scheduler.findDueJobs(5)).isEmpty();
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

    @DisplayName("同一分片两条计划在同一秒到期时，逐条翻页仍各生成一次执行和待发消息")
    @Test
    void scansEqualFireTimesAcrossPagesWithoutSkippingOrDuplicating() {
        scheduler.checkConfiguration();
        leases.heartbeat();
        allocator.balance(leases.elect(0));
        jdbcClient.sql("""
                INSERT INTO scheduler_job (job_name, cron_expression, next_fire_time, shard_id)
                VALUES ('同秒计划甲', '0 0 8 * * *', '2001-06-01 00:00:00', 9),
                       ('同秒计划乙', '0 0 8 * * *', '2001-06-01 00:00:00', 9)
                """).update();

        scheduler.scanDueJobs();

        assertThat(jdbcClient.sql("""
                SELECT e.job_name
                FROM job_execution e JOIN job_outbox o ON o.execution_id = e.execution_id
                WHERE e.shard_id = 9 AND e.scheduled_time = '2001-06-01 00:00:00'
                  AND e.status = 'WAITING' AND o.attempt_no = 1 AND o.status = 'PENDING'
                ORDER BY e.execution_id
                """).query(String.class).list()).containsExactly("同秒计划甲", "同秒计划乙");
    }

    @DisplayName("新增十六个排在前面的节点后，配额为零的原节点必须交出全部分片")
    @Test
    void liveNodeWithZeroQuotaStopsRenewing() {
        leases.heartbeat();
        long term = leases.elect(0);
        allocator.balance(term);
        assertThat(leases.owned()).hasSize(16);
        // 用固定编号让新增节点的排序均早于本进程的随机 UUID。
        for (int index = 0; index < 16; index++) {
            jdbcClient.sql("""
                    INSERT INTO scheduler_node (node_id, heartbeat_at, capacity) VALUES (?, UTC_TIMESTAMP(6), 1)
                    """).param("00000000-0000-0000-0000-%012d".formatted(index)).update();
        }
        allocator.balance(term);
        assertThat(leases.owned()).isEmpty();
    }

    @DisplayName("独立连接占用节点容量时，续租和增加分片均跳过未提交的空位")
    @Test
    void capacityChangesExcludeRenewalAndNewAssignments(@Autowired DataSource dataSource) throws SQLException {
        long term = leases.elect(0);
        jdbcClient.sql("""
                UPDATE scheduler_shard SET owner_id = ?, epoch = 1, lease_until = UTC_TIMESTAMP(6) + INTERVAL 1 MINUTE
                WHERE shard_id = 0
                """).param(leases.nodeId()).update();
        ShardLease shard = leases.owned().getFirst();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO scheduler_node (node_id, heartbeat_at, capacity) VALUES (?, UTC_TIMESTAMP(6), 1)
                    """)) {
                statement.setString(1, leases.nodeId());
                statement.executeUpdate();
                assertThat(leases.renew(shard)).isFalse();
                assertThat(leases.assign(term, 1, leases.nodeId())).isFalse();
            } finally {
                connection.rollback();
            }
        }
        leases.heartbeat();
        assertThat(leases.renew(shard)).isTrue();
    }
}
