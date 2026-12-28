package com.xq.admin.query.controller;

import com.xq.admin.query.dto.ExecutionQueryDTO;
import com.xq.admin.query.dto.JobQueryDTO;
import com.xq.admin.query.dto.MessageQueryDTO;
import com.xq.admin.query.dto.OverviewQueryDTO;
import com.xq.admin.query.dto.ResourceQueryDTO;
import com.xq.admin.query.service.QueryService;
import com.xq.admin.query.vo.ExecutionDetailVO;
import com.xq.admin.query.vo.ExecutionVO;
import com.xq.admin.query.vo.HistoryEntryVO;
import com.xq.admin.query.vo.JobVO;
import com.xq.admin.query.vo.MessageVO;
import com.xq.admin.query.vo.OverviewVO;
import com.xq.admin.query.vo.PageVO;
import com.xq.admin.query.vo.ResourceVO;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 控制台只读接口。保留页面直接消费的分页对象、详情对象和历史数组。 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class QueryApi {
    private final QueryService service;

    /** 按编号、文件名或上传请求分页查询脚本，默认返回所有准备状态。 */
    @GetMapping("/resources")
    public PageVO<ResourceVO> resources(@ModelAttribute ResourceQueryDTO query) {
        return service.pageResources(query);
    }

    /** 查询计划列表，页码从 1 开始，默认每页 20 条。 */
    @GetMapping("/jobs")
    public PageVO<JobVO> jobs(@ModelAttribute JobQueryDTO query) {
        return service.pageJobs(query);
    }

    /** 调度节点离线时沿用同一执行编号游标，计划不存在返回 404。 */
    @GetMapping("/jobs/{jobId}/executions")
    public List<HistoryEntryVO> history(@PathVariable long jobId, @RequestParam(defaultValue = "20") int limit,
                                        @RequestParam(required = false) Long beforeExecutionId) {
        return service.listHistory(jobId, limit, beforeExecutionId);
    }

    /** 按状态、时间和关联编号筛选执行，返回分页结果。 */
    @GetMapping("/executions")
    public PageVO<ExecutionVO> executions(@ModelAttribute ExecutionQueryDTO query) {
        return service.pageExecutions(query);
    }

    /** 查询指定编号的执行及其尝试，记录已清理时返回 404。 */
    @GetMapping("/executions/{id}")
    public ExecutionDetailVO detail(@PathVariable long id) {
        return service.getExecution(id);
    }

    /** 按消息属性和创建时间查询，默认包括压测消息。 */
    @GetMapping("/messages")
    public PageVO<MessageVO> messages(@ModelAttribute MessageQueryDTO query) {
        return service.pageMessages(query);
    }

    /** 汇总指定时间区间的执行，默认查询上海时区当日。 */
    @GetMapping("/overview")
    public OverviewVO overview(@ModelAttribute OverviewQueryDTO query) {
        return service.getOverview(query);
    }
}
