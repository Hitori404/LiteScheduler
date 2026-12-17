package com.xq.litescheduler.executor;

/** 标记已确认的坏消息，数据库异常不属于此类。 */
public class InvalidExecutionMessageException extends RuntimeException {

    /** 用于记录拒收原因，入参为可追查的错误描述，无返回值。 */
    public InvalidExecutionMessageException(String reason) {
        super(reason);
    }
}
