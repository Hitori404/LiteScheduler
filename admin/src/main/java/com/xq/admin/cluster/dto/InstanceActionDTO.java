package com.xq.admin.cluster.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.xq.admin.cluster.Compose.Action;
import tools.jackson.databind.JsonNode;

/**
 * 实例动作请求。启动只能有 action，停止和重启还必须提交原节点的非空字符串编号。
 * 保留字段数以区分未传、显式 null 和额外参数，避免默认类型转换放宽原来的限制。
 *
 * @param action 预配置的动作名称
 * @param nodeId 用户确认的节点编号，启动时不得提供
 * @param fieldCount 客户端实际提交的字段数量
 */
public record InstanceActionDTO(String action, String nodeId, int fieldCount) {
    /** 仅接受字符串节点编号，防止数字被静默转换为字符串。 */
    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public static InstanceActionDTO from(JsonNode body) {
        JsonNode id = body.path("nodeId");
        return new InstanceActionDTO(body.path("action").asString(null), id.isString() ? id.asString() : null,
                body.size());
    }

    /** 检查动作对应的精确字段集合，不允许透传命令或目标参数。 */
    public boolean isValidFor(Action requested) {
        return requested == Action.START ? fieldCount == 1 : fieldCount == 2 && nodeId != null && !nodeId.isBlank();
    }
}
