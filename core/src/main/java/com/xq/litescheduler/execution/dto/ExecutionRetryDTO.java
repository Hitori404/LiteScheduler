package com.xq.litescheduler.execution.dto;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.math.BigInteger;

/**
 * 立即重试请求，执行编号取自路径。
 *
 * @param expectedAttempt 客户端看到的正整数尝试编号，缺失或类型不符时为空
 */
@JsonDeserialize(using = ExecutionRetryDTO.Reader.class)
public record ExecutionRetryDTO(Integer expectedAttempt) {
    /** 类型错误留到管理令牌校验通过后再报告，不接受浮点、字符串或溢出的整数。 */
    static final class Reader extends ValueDeserializer<ExecutionRetryDTO> {
        /** {@inheritDoc} */
        @Override
        public ExecutionRetryDTO getNullValue(DeserializationContext context) {
            return new ExecutionRetryDTO(null);
        }

        /** {@inheritDoc} */
        @Override
        public ExecutionRetryDTO deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.isExpectedStartObjectToken()) {
                parser.skipChildren();
                return getNullValue(context);
            }
            Integer attempt = null;
            String field;
            while ((field = parser.nextName()) != null) {
                parser.nextToken();
                if ("expectedAttempt".equals(field)) {
                    attempt = readAttempt(parser);
                }
                parser.skipChildren();
            }
            return new ExecutionRetryDTO(attempt);
        }

        private Integer readAttempt(JsonParser parser) {
            if (!parser.isExpectedNumberIntToken()) {
                return null;
            }
            BigInteger number = parser.getBigIntegerValue();
            return number.bitLength() < Integer.SIZE ? number.intValue() : null;
        }
    }
}
