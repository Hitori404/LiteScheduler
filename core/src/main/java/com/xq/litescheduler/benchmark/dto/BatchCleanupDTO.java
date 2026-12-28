package com.xq.litescheduler.benchmark.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import tools.jackson.databind.JsonNode;

/**
 * 由管理服务提供的报告证明。
 *
 * @param reportId 已保存的报告编号，必须与批次相同
 * @param receipt 仅用于校验报告持久化的内部凭据，不写入日志
 */
public record BatchCleanupDTO(String reportId, String receipt) {
    /** 缺失的证明字段保留为空串，由业务层在鉴权后统一拒绝。 */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static BatchCleanupDTO parse(JsonNode proof) {
        return new BatchCleanupDTO(proof.path("reportId").asString(""), proof.path("receipt").asString(""));
    }
}
