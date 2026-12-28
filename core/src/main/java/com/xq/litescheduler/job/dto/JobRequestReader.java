package com.xq.litescheduler.job.dto;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

import java.math.BigInteger;

/**
 * 保持旧协议的严格类型和校验顺序。仅采集三个允许写入的字段，不将数字转为名称，
 * 也不将小数或带引号的版本转为整数。类型不符与缺失都交给业务校验返回原有错误说明。
 *
 * @param <T> 当前操作允许写入的请求类型
 */
abstract class JobRequestReader<T> extends ValueDeserializer<T> {
    /** 按当前操作构造请求，忽略与本操作无关的字段。 */
    abstract T build(String name, String cron, Long version);

    /** {@inheritDoc} */
    @Override
    public T getNullValue(DeserializationContext context) {
        return build(null, null, null);
    }

    /** {@inheritDoc} */
    @Override
    public T deserialize(JsonParser parser, DeserializationContext context) {
        if (!parser.isExpectedStartObjectToken()) {
            parser.skipChildren();
            return getNullValue(context);
        }
        String name = null;
        String cron = null;
        Long version = null;
        String field;
        while ((field = parser.nextName()) != null) {
            JsonToken token = parser.nextToken();
            switch (field) {
                case "jobName" -> name = token == JsonToken.VALUE_STRING ? parser.getString() : null;
                case "cronExpression" -> cron = token == JsonToken.VALUE_STRING ? parser.getString() : null;
                case "version" -> version = readVersion(parser);
                default -> {
                    // 创建时允许旧客户端额外发送状态等字段，但这些值不能参与写入。
                }
            }
            parser.skipChildren();
        }
        return build(name, cron, version);
    }

    private Long readVersion(JsonParser parser) {
        if (!parser.isExpectedNumberIntToken()) {
            return null;
        }
        BigInteger number = parser.getBigIntegerValue();
        return number.bitLength() < Long.SIZE ? number.longValue() : null;
    }

    /** 创建时不接收客户端传入的版本。 */
    static final class Create extends JobRequestReader<JobCreateDTO> {
        @Override
        JobCreateDTO build(String name, String cron, Long version) {
            return new JobCreateDTO(name, cron);
        }
    }

    /** 修改时接收名称、规则和预期版本。 */
    static final class Update extends JobRequestReader<JobUpdateDTO> {
        @Override
        JobUpdateDTO build(String name, String cron, Long version) {
            return new JobUpdateDTO(name, cron, version);
        }
    }

    /** 暂停、恢复只接收预期版本。 */
    static final class Version extends JobRequestReader<JobVersionDTO> {
        @Override
        JobVersionDTO build(String name, String cron, Long version) {
            return new JobVersionDTO(version);
        }
    }
}
