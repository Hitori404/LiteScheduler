package com.xq.litescheduler.deployment.service;

import com.xq.litescheduler.deployment.vo.Readiness;
import com.xq.litescheduler.deployment.vo.RuntimeInfo;

import java.util.Optional;

/** 调度节点的运行状态与就绪判定。 */
public interface DeploymentService {
    /** 单独采集消费端和队列，队列不可用时仍返回节点身份。 */
    RuntimeInfo runtime();

    /** 核对租约、消费者及队列声明后返回节点身份，任一条件不满足时返回空。 */
    Optional<Readiness> readiness();
}
