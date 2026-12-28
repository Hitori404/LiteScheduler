package com.xq.litescheduler.job.dto;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * 保持旧协议的类型和校验顺序，不将数字转为名称，也不将小数或字符串转为整数。
 * 读取阶段只记录字段类型和存在性，交由具体操作在授权、版本及幂等检查的相应步骤报告错误。
 *
 * @param <T> 当前操作允许写入的请求类型
 */
abstract class JobRequestReader<T> extends ValueDeserializer<T> {
    /** 每个请求独立保存可接受的字段，操作专用 DTO 只取得允许写入的部分。 */
    static final class Fields {
        private String name;
        private String cron;
        private String requestId;
        private boolean versionProvided;
        private Long version;
        private JobProgramDTO.Field<String> mode;
        private JobProgramDTO.Field<String> resourceId;
        private JobProgramDTO.Field<List<String>> arguments;
        private JobProgramDTO.Field<Integer> timeoutSeconds;
        private JobProgramDTO.Field<Integer> maxAttempts;

        private JobProgramDTO program() {
            return new JobProgramDTO(mode, resourceId, arguments, timeoutSeconds, maxAttempts);
        }
    }

    /** 按当前操作构造请求，忽略与本操作无关的字段。 */
    abstract T build(Fields fields);

    /** {@inheritDoc} */
    @Override
    public T getNullValue(DeserializationContext context) {
        return build(new Fields());
    }

    /** {@inheritDoc} */
    @Override
    public T deserialize(JsonParser parser, DeserializationContext context) {
        if (!parser.isExpectedStartObjectToken()) {
            parser.skipChildren();
            return getNullValue(context);
        }
        Fields fields = new Fields();
        String field;
        while ((field = parser.nextName()) != null) {
            JsonToken token = parser.nextToken();
            switch (field) {
                case "jobName" -> fields.name = text(parser);
                case "cronExpression" -> fields.cron = text(parser);
                case "requestId" -> fields.requestId = text(parser);
                case "version" -> {
                    fields.versionProvided = true;
                    fields.version = readVersion(parser);
                }
                case "executionMode" -> fields.mode = new JobProgramDTO.Field<>(text(parser));
                case "resourceId" -> fields.resourceId = new JobProgramDTO.Field<>(
                        token == JsonToken.VALUE_NUMBER_INT ? parser.getString() : text(parser));
                case "arguments" -> fields.arguments = new JobProgramDTO.Field<>(readArguments(parser));
                case "timeoutSeconds" -> fields.timeoutSeconds = new JobProgramDTO.Field<>(integer(parser));
                case "maxAttempts" -> fields.maxAttempts = new JobProgramDTO.Field<>(integer(parser));
                default -> {
                    // 允许旧客户端额外发送状态等字段，这些值不能参与写入。
                }
            }
            parser.skipChildren();
        }
        return build(fields);
    }

    private String text(JsonParser parser) {
        return parser.hasToken(JsonToken.VALUE_STRING) ? parser.getString() : null;
    }

    /** 非数组与含非法元素的数组对应不同的错误，后者保留空元素以便按原顺序校验。 */
    private List<String> readArguments(JsonParser parser) {
        if (!parser.isExpectedStartArrayToken()) {
            return null;
        }
        List<String> values = new ArrayList<>();
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            values.add(text(parser));
            parser.skipChildren();
        }
        return values;
    }

    private Long readVersion(JsonParser parser) {
        if (!parser.isExpectedNumberIntToken()) {
            return null;
        }
        BigInteger number = parser.getBigIntegerValue();
        return number.bitLength() < Long.SIZE ? number.longValue() : null;
    }

    private Integer integer(JsonParser parser) {
        Long value = readVersion(parser);
        return value != null && value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE ? value.intValue() : null;
    }

    /** 创建时不接收客户端传入的版本。 */
    static final class Create extends JobRequestReader<JobCreateDTO> {
        @Override
        JobCreateDTO build(Fields fields) {
            return new JobCreateDTO(fields.name, fields.cron, fields.program());
        }
    }

    /** 修改时接收名称、规则、预期版本和可选程序设置。 */
    static final class Update extends JobRequestReader<JobUpdateDTO> {
        @Override
        JobUpdateDTO build(Fields fields) {
            return new JobUpdateDTO(fields.name, fields.cron, fields.version, fields.program());
        }
    }

    /** 暂停、恢复只接收预期版本。 */
    static final class Version extends JobRequestReader<JobVersionDTO> {
        @Override
        JobVersionDTO build(Fields fields) {
            return new JobVersionDTO(fields.version);
        }
    }

    /** 手动执行需要请求编号，旧客户端可以省略确认版本。 */
    static final class Run extends JobRequestReader<JobRunDTO> {
        @Override
        JobRunDTO build(Fields fields) {
            return new JobRunDTO(fields.requestId, fields.versionProvided, fields.version);
        }
    }
}
