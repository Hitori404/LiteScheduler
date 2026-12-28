package com.xq.admin.cluster.enums;

import com.xq.admin.common.exception.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

/** 集群控制错误，编号仅供内部诊断，外部保留原状态与提示。 */
@Getter
@RequiredArgsConstructor
public enum ClusterErrorCode implements ErrorCode {
    /** 上一次实例操作尚未完成。 */
    BUSY(1301, "上一次实例操作尚未完成", HttpStatus.CONFLICT),
    /** 节点身份已变化，请重新确认。 */
    NODE_CHANGED(1302, "节点身份已变化，请重新确认", HttpStatus.CONFLICT),
    /** 实例不可启动。 */
    CANNOT_START(1303, "实例不可启动", HttpStatus.CONFLICT),
    /** 无法确认其他可用实例或目标心跳。 */
    CANNOT_STOP(1304, "无法确认其他可用实例或目标心跳", HttpStatus.CONFLICT),
    /** Docker 暂不可用。 */
    DOCKER_OFFLINE(1305, "Docker 暂不可用", HttpStatus.SERVICE_UNAVAILABLE),
    /** Docker Compose 暂不可用，请检查演示环境。 */
    COMPOSE_UNAVAILABLE(1306, "Docker Compose 暂不可用，请检查演示环境", HttpStatus.SERVICE_UNAVAILABLE),
    /** 仅可操作预配置的 app-a 至 app-e。 */
    INVALID_TARGET(1307, "仅可操作预配置的 app-a 至 app-e", HttpStatus.BAD_REQUEST),
    /** 实例动作无效。 */
    INVALID_ACTION(1308, "实例动作无效", HttpStatus.BAD_REQUEST),
    /** 参数无效，停止和重启必须确认节点编号。 */
    INVALID_REQUEST(1309, "参数无效，停止和重启必须确认节点编号", HttpStatus.BAD_REQUEST);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
}
