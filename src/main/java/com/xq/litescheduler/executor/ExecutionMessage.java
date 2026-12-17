package com.xq.litescheduler.executor;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

/**
 * 共享队列中指向一次执行尝试的三个编号。
 *
 * @param messageId 待发消息编号
 * @param executionId 本次执行编号
 * @param attemptNo 执行尝试编号
 */
public record ExecutionMessage(long messageId, long executionId, int attemptNo) {

    /**
     * 从 JSON 读取三个正整数，避免把字符串、小数或溢出的值转换成其他有效编号。
     *
     * @param reader 检查重复字段及尾部内容的 JSON 读取器
     * @param body RabbitMQ 原始消息体
     * @return 通过格式检查的消息
     */
    public static ExecutionMessage Parse(ObjectReader reader, byte[] body) {
        JsonNode root;
        try {
            root = reader.readTree(body);
        } catch (JacksonException exception) {
            String reason = exception.getOriginalMessage();
            if (reason != null && reason.startsWith("Duplicate property")) {
                throw new InvalidExecutionMessageException("JSON 存在重复字段");
            }
            if (reason != null && reason.startsWith("Trailing token")) {
                throw new InvalidExecutionMessageException("JSON 存在尾随内容");
            }
            throw new InvalidExecutionMessageException("JSON 格式无效，" + exception.getClass().getSimpleName());
        }
        if (root == null || !root.isObject()) {
            throw new InvalidExecutionMessageException("消息体必须是 JSON 对象");
        }
        JsonNode messageId = root.path("messageId");
        JsonNode executionId = root.path("executionId");
        JsonNode attemptNo = root.path("attemptNo");
        if (root.size() != 3 || !IsPositiveId(messageId) || !IsPositiveId(executionId)
                || !IsPositiveId(attemptNo) || !attemptNo.canConvertToInt()) {
            throw new InvalidExecutionMessageException("消息必须只含三个有效正整数，messageId=" + DescribeId(messageId)
                    + "，executionId=" + DescribeId(executionId) + "，attemptNo=" + DescribeId(attemptNo));
        }
        return new ExecutionMessage(messageId.longValue(), executionId.longValue(), attemptNo.intValue());
    }

    /** 检查传入的编号节点，正整数且不超过 long 范围时返回 true。 */
    private static boolean IsPositiveId(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() > 0;
    }

    /** 根据编号节点返回可追查的整数或节点类型，避免把任意消息内容写入日志。 */
    private static String DescribeId(JsonNode value) {
        if (value.isIntegralNumber() && value.canConvertToLong()) {
            return Long.toString(value.longValue());
        }
        return value.getNodeType().name();
    }
}
