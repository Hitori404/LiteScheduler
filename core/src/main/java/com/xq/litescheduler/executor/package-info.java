/**
 * 消费共享队列的执行消息，按执行租约打印原计划快照并写回结果。
 * 执行器不修改调度计划，也不负责生成下一次尝试。
 */
package com.xq.litescheduler.executor;
