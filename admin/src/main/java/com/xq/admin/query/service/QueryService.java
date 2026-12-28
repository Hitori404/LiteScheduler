package com.xq.admin.query.service;

import com.xq.admin.common.exception.BusinessException;
import com.xq.admin.query.dto.ExecutionQueryDTO;
import com.xq.admin.query.dto.JobQueryDTO;
import com.xq.admin.query.dto.MessageQueryDTO;
import com.xq.admin.query.dto.OverviewQueryDTO;
import com.xq.admin.query.dto.ResourceQueryDTO;
import com.xq.admin.query.vo.ExecutionDetailVO;
import com.xq.admin.query.vo.ExecutionVO;
import com.xq.admin.query.vo.HistoryEntryVO;
import com.xq.admin.query.vo.JobVO;
import com.xq.admin.query.vo.MessageVO;
import com.xq.admin.query.vo.OverviewVO;
import com.xq.admin.query.vo.PageVO;
import com.xq.admin.query.vo.ResourceVO;

import java.util.List;

/**
 * 控制台只读查询。每次调用使用同一事务快照，非法编号、页码或时间范围抛出 {@link BusinessException}。
 */
public interface QueryService {
    /** 按资源编号倒序分页，文件名按字面量筛选，上传请求编号用于核实应答丢失的登记结果。 */
    PageVO<ResourceVO> pageResources(ResourceQueryDTO query);

    /** 按计划编号升序分页，默认不包括压测计划。 */
    PageVO<JobVO> pageJobs(JobQueryDTO query);

    /** 读取正整数计划编号的历史，页长 1 至 100，首屏不传游标。计划不存在时抛出业务异常。 */
    List<HistoryEntryVO> listHistory(long jobId, int limit, Long beforeExecutionId);

    /** 按定时触发或手动受理时间、执行编号倒序分页，应用所有过滤条件后统计总数。 */
    PageVO<ExecutionVO> pageExecutions(ExecutionQueryDTO query);

    /** 同时读取指定执行及按编号排序的尝试，执行不存在时抛出业务异常。 */
    ExecutionDetailVO getExecution(long executionId);

    /** 按消息编号倒序分页，默认包含压测消息。 */
    PageVO<MessageVO> pageMessages(MessageQueryDTO query);

    /** 汇总执行时间区间内的状态分布和最新执行，另返回不受时间范围限制的计划及等待重试数量。 */
    OverviewVO getOverview(OverviewQueryDTO query);
}
