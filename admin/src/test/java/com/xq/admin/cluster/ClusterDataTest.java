package com.xq.admin.cluster;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** 在专用 MySQL 库上验证时区、长整型任期与过期边界，测试数据随事务回滚。 */
@SpringBootTest(properties = "spring.datasource.hikari.read-only=false")
@EnabledIfSystemProperty(named = "cluster.test.mysql", matches = "true")
@Transactional
class ClusterDataTest {
    @Test
    @DisplayName("心跳超时的节点失效，主租约与分片任期保持字符串精度")
    void readsConsistentSnapshot(@Autowired JdbcClient jdbc, @Autowired ClusterData data) {
        jdbc.sql("""
                INSERT INTO scheduler_node (node_id, heartbeat_at, capacity)
                VALUES ('older', '2000-01-01 00:00:00.123456', 1), ('live', UTC_TIMESTAMP(6), 16)
                """).update();
        jdbc.sql("""
                UPDATE leader_lease SET owner_id = 'live', term = 9007199254740993,
                       lease_until = UTC_TIMESTAMP(6) + INTERVAL 1 MINUTE
                WHERE lease_id = 1
                """).update();
        jdbc.sql("""
                UPDATE scheduler_shard SET owner_id = 'older', epoch = 9007199254740995,
                       lease_until = UTC_TIMESTAMP(6), handing_over = true WHERE shard_id = 0
                """).update();

        ClusterData.Snapshot snapshot = data.snapshot();

        assertThat(snapshot.alive("live")).isTrue();
        assertThat(snapshot.alive("older")).isFalse();
        assertThat(snapshot.nodes()).contains(new ClusterData.Node("older", Instant.parse("2000-01-01T00:00:00.123456Z"),
                1, false));
        assertThat(snapshot.leader().term()).isEqualTo("9007199254740993");
        assertThat(snapshot.leader().valid()).isTrue();
        assertThat(snapshot.shards()).hasSize(16);
        assertThat(snapshot.shards().getFirst().epoch()).isEqualTo("9007199254740995");
        assertThat(snapshot.shards().getFirst().handingOver()).isTrue();
        assertThat(snapshot.shards().getFirst().valid()).isFalse();
        assertThat(data.outbox()).isEqualTo(new ClusterData.Outbox(0, 0));
    }
}
