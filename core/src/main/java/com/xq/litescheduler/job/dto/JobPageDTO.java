package com.xq.litescheduler.job.dto;

import com.xq.litescheduler.common.exception.BusinessException;
import com.xq.litescheduler.job.enums.JobErrorCode;

/**
 * 计划及单计划执行历史使用相同的分页约束，各查询保留原有游标方向。
 *
 * @param limit 每页 1 至 100 条
 * @param cursor 上页末项的正整数编号，首页为空
 */
public record JobPageDTO(int limit, Long cursor) {
    /** 在检查计划是否存在之前拒绝无效的分页条件。 */
    public JobPageDTO {
        if (limit < 1 || limit > 100 || cursor != null && cursor <= 0) {
            throw new BusinessException(JobErrorCode.INVALID_PAGE);
        }
    }
}
