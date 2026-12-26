/**
 * 调度模块按数据库时间查找授权分片内的到期任务，核对分片任期和计划版本，
 * 抢占成功的事务同时推进计划、创建执行记录、写入待发消息。
 */
package com.xq.litescheduler.scheduler;
