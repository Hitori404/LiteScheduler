package com.xq.litescheduler.scheduler;

import com.xq.litescheduler.common.TraceContext;
import com.xq.litescheduler.executor.ExecutionTransaction;
import com.xq.litescheduler.scheduler.mapper.SchedulerMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** 后台任务共用启动检查，心跳与续租使用独立线程池。 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "litescheduler.background.enabled", matchIfMissing = true)
public class SchedulingConfiguration {

    /** 用调度、执行组件和数据库检查表及分片基础数据，确认续租间隔短于租期。 */
    public SchedulingConfiguration(MySqlJobScheduler scheduler, ExecutionTransaction executor, SchedulerMapper mapper,
                                   @Value("${litescheduler.cluster.interval-ms:2000}") long intervalMillis,
                                   @Value("${litescheduler.cluster.lease-seconds:12}") int leaseSeconds) {
        if (intervalMillis <= 0 || intervalMillis >= leaseSeconds * 1000L) {
            throw new IllegalArgumentException("心跳间隔必须为正且短于租期");
        }
        scheduler.checkConfiguration();
        executor.checkSchema();
        boolean ready = mapper.isClusterReady();
        if (!ready) {
            throw new IllegalStateException("缺少选主行或分片 0 到 15，请核对升级脚本和 scheduler_job.sql");
        }
        mapper.checkClusterColumns();
    }

    /** 提供调度、消息分发、分配、执行恢复及告警各自可用的线程。 */
    @Bean("taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setTaskDecorator(TraceContext::wrap);
        scheduler.setPoolSize(5);
        scheduler.setThreadNamePrefix("scheduler-");
        return scheduler;
    }

    /** 两个独立线程分别运行心跳选主和分片续租。 */
    @Bean("leaseScheduler")
    public ThreadPoolTaskScheduler leaseScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setTaskDecorator(TraceContext::wrap);
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("lease-");
        return scheduler;
    }
}
