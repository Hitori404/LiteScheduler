package com.xq.admin.query.vo;

import lombok.Getter;
import lombok.Setter;

import java.util.List;

/** 单次尝试的输出采集状态和公开文件信息，由 Mapper 按尝试编号聚合。 */
@Getter
@Setter
public class AttemptOutputVO {
    /** 尝试编号，从 1 开始。 */
    private int attemptNo;
    /** 该次尝试是否仍在采集日志和产物。 */
    private boolean collecting;
    /** 采集异常时的提示，无异常时为空。 */
    private String reason;
    /** 按种类、文件名和编号排序的文件，无文件时返回空列表。 */
    private List<AttemptFileVO> files;
}
