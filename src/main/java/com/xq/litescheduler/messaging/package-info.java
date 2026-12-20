/**
 * 从 job_outbox 领取待发消息，向 RabbitMQ 发布并按本轮领取凭证写回结果。
 */
package com.xq.litescheduler.messaging;
