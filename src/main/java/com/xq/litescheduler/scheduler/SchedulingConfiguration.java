package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.executor.ExecutionTransaction;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** 后台任务共用启动检查，心跳与续租使用独立线程池。 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "litescheduler.background.enabled", matchIfMissing = true)
public class SchedulingConfiguration {

    /** 用调度、执行组件和数据库检查表及分片基础数据，确认续租间隔短于租期。 */
    public SchedulingConfiguration(MySqlJobScheduler scheduler, ExecutionTransaction executor, JdbcClient jdbcClient,
                                   @Value("${litescheduler.cluster.interval-ms:2000}") long intervalMillis,
                                   @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds) {
        if (intervalMillis <= 0 || intervalMillis >= leaseSeconds * 1000L) {
            throw new IllegalArgumentException("心跳间隔必须为正且短于租期");
        }
        scheduler.CheckConfiguration();
        executor.CheckSchema();
        boolean ready = jdbcClient.sql("""
                SELECT COUNT(*) = 16 AND MIN(shard_id) = 0 AND MAX(shard_id) = 15
                       AND EXISTS (SELECT 1 FROM leader_lease WHERE lease_id = 1)
                FROM scheduler_shard
                """).query(Boolean.class).single();
        if (!ready) {
            throw new IllegalStateException("缺少选主行或分片 0 到 15，请核对升级脚本和 scheduler_job.sql");
        }
        jdbcClient.sql("""
                SELECT n.node_id, n.heartbeat_at, n.capacity, l.owner_id, l.term, l.lease_until,
                       s.owner_id, s.epoch, s.lease_until, s.handing_over
                FROM scheduler_node n, leader_lease l, scheduler_shard s LIMIT 0
                """).query().listOfRows();
    }

    /** 提供调度、消息分发、分配、执行恢复及告警各自可用的线程。 */
    @Bean("taskScheduler")
    public ThreadPoolTaskScheduler TaskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(5);
        scheduler.setThreadNamePrefix("scheduler-");
        return scheduler;
    }

    /** 两个独立线程分别运行心跳选主和分片续租。 */
    @Bean("leaseScheduler")
    public ThreadPoolTaskScheduler LeaseScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("lease-");
        return scheduler;
    }
}
