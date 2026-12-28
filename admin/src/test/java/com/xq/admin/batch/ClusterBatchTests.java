package com.xq.admin.batch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import java.util.Map;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 使用可回滚的测试库夹具，验证对账完全独立于执行记录。 */
@SpringBootTest(properties = {"spring.datasource.hikari.read-only=false", "console.token=batch-test"})
@EnabledIfSystemProperty(named = "batches.test.mysql", matches = "true")
@Transactional
class ClusterBatchTests {
    private final JdbcClient jdbc;
    private final ClusterBatch cluster;

    @Autowired
    ClusterBatchTests(JdbcClient jdbc, ClusterBatch cluster) {
        this.jdbc = jdbc;
        this.cluster = cluster;
    }

    @Test
    @DisplayName("缺失与失败执行计入积压，未采集的启动耗时保留空值")
    void missingAndFailedOccurrencesStayInBacklogAndNoClaimTimeIsSubstitutedForStart() {
        String id = UUID.randomUUID().toString();
        jdbc.sql("CALL register_benchmark(?,1,'*/5 * * * * *','2026-01-01 00:00:00')").param(id).update();
        String job = jdbc.sql("SELECT job_id FROM benchmark_job WHERE batch_id=?").param(id).query(String.class).single();
        jdbc.sql("UPDATE benchmark_batch SET stopped_at='2026-01-01 00:00:12' WHERE batch_id=?").param(id).update();
        jdbc.sql("UPDATE scheduler_job SET enabled=0 WHERE job_id=?").param(job).update();
        jdbc.sql("""
                INSERT INTO job_execution (job_id,job_name,scheduled_time,status,current_attempt,created_at)
                VALUES (?,'demo','2026-01-01 00:00:00','SUCCESS',1,UTC_TIMESTAMP()),
                       (?,'demo','2026-01-01 00:00:10','FAILED',1,UTC_TIMESTAMP())
                """).params(job,job).update();
        Map<String, Object> summary = cluster.sample(id);
        assertThat(summary).containsEntry("ok", false).containsEntry("stopped", true)
                .containsEntry("cleanupAllowed", false).containsEntry("startP99", null)
                .containsEntry("drainMs", null).containsEntry("due", 3L)
                .containsEntry("failed", 1L).containsEntry("completed", 1L)
                .containsEntry("remaining", 0L).containsEntry("backlog", 2L);
        assertThat(summary.get("missing")).isEqualTo(List.of(job + "@2026-01-01T00:00:05Z"));
        assertThatThrownBy(() -> cluster.clean(id, id)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("报告");
    }
}
