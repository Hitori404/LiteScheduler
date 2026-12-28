package com.xq.admin.batch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 在独立内存库执行六条 XML 查询。MySQL 时间函数以固定测试时钟代替，真实存储过程另测。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:batch_mapper;MODE=MySQL",
        "spring.datasource.hikari.read-only=false",
        "console.project=disabled"
})
public class ClusterBatchMapperTest {
    private final JdbcClient jdbc;
    private final ClusterBatch cluster;

    @Autowired
    ClusterBatchMapperTest(JdbcClient jdbc, ClusterBatch cluster) {
        this.jdbc = jdbc;
        this.cluster = cluster;
    }

    /** H2 的 UTC_TIMESTAMP 别名，返回固定的微秒级 UTC 采样时间。 */
    public static LocalDateTime sampledAt(int precision) {
        return LocalDateTime.parse("2026-01-01T00:00:03.123456");
    }

    @Test
    @DisplayName("批次只统计活跃节点有效分片，任一投递未确认都不允许清理")
    void mapsSnapshotAndRequiresAllDeliveriesAcknowledged() {
        jdbc.sql("""
                CREATE ALIAS UTC_TIMESTAMP FOR 'com.xq.admin.batch.ClusterBatchMapperTest.sampledAt';
                CREATE TABLE benchmark_batch (batch_id VARCHAR, registered INT, cron_expression VARCHAR,
                    first_fire_time DATETIME, started_at DATETIME, stopped_at DATETIME, cleaned_at DATETIME);
                INSERT INTO benchmark_batch VALUES ('batch',1,'*/5 * * * * *','2026-01-01 00:00:00',
                    '2026-01-01 00:00:00','2026-01-01 00:00:02',NULL);
                CREATE TABLE scheduler_node (node_id VARCHAR, heartbeat_at DATETIME);
                INSERT INTO scheduler_node VALUES ('a','2026-01-01'),('b','2026-01-01'),('offline','2025-01-01');
                CREATE TABLE scheduler_shard (shard_id INT, owner_id VARCHAR, lease_until DATETIME, handing_over BOOLEAN);
                INSERT INTO scheduler_shard VALUES (1,'a','2026-01-02',FALSE),(2,'a','2026-01-02',TRUE),
                    (3,'b','2026-01-01',FALSE);
                CREATE TABLE benchmark_job (job_id BIGINT, batch_id VARCHAR);
                INSERT INTO benchmark_job VALUES (1,'batch');
                CREATE TABLE scheduler_job (job_id BIGINT, enabled BOOLEAN);
                INSERT INTO scheduler_job VALUES (1,FALSE);
                CREATE TABLE job_execution (job_id BIGINT, execution_id BIGINT, scheduled_time DATETIME,
                    status VARCHAR, current_attempt INT);
                INSERT INTO job_execution VALUES (1,42,'2026-01-01','SUCCESS',1);
                CREATE TABLE job_attempt (execution_id BIGINT, attempt_no INT, finished_at DATETIME);
                INSERT INTO job_attempt VALUES (42,1,'2026-01-01 00:00:01');
                CREATE TABLE job_outbox (message_id BIGINT, execution_id BIGINT, attempt_no INT, status VARCHAR);
                INSERT INTO job_outbox VALUES (21,42,1,'SENT');
                CREATE TABLE benchmark_delivery (message_id BIGINT, acked_at DATETIME);
                INSERT INTO benchmark_delivery VALUES (21,'2026-01-01 00:00:01'),(21,NULL)
                """).update();

        Map<String, Object> sample = cluster.sample("batch");

        assertThat(sample).containsEntry("shardsByNode", Map.of("a", 1L, "b", 0L))
                .containsEntry("sampledAt", "2026-01-01T00:00:03.123456Z")
                .containsEntry("completed", 1L).containsEntry("sent", 1L).containsEntry("drainMs", 1000L)
                .containsEntry("ok", true).containsEntry("cleanupAllowed", false)
                .containsEntry("cleanupReason", "仍有待发布消息或无法确认所有投递已消费");
        jdbc.sql("DELETE FROM scheduler_job WHERE job_id = 1").update();
        assertThat(cluster.sample("batch")).containsEntry("cleanupReason", "批次计划归属不清");
    }
}
