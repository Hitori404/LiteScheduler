package com.xq.litescheduler.api;

import com.xq.litescheduler.execution.dto.ExecutionRetryDTO;
import com.xq.litescheduler.execution.service.ExecutionService;
import com.xq.litescheduler.execution.vo.ExecutionDetailVO;
import com.xq.litescheduler.execution.vo.ExecutionVO;
import com.xq.litescheduler.job.dto.JobPageDTO;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 提供执行历史、尝试详情和状态操作，保留旧控制台的 JSON 字段和 HTTP 状态。 */
@RestController
public class ExecutionApi {
    private final ExecutionService executions;
    private final String token;

    /** 注入执行管理服务和管理令牌，令牌未配置时禁止立即重试。 */
    public ExecutionApi(ExecutionService executions, @Value("${console.token:}") String token) {
        this.executions = executions;
        this.token = token;
    }

    /** 查询指定计划的历史，返回小于游标的执行，按编号倒序排列，每页 1 至 100 条。 */
    @GetMapping("/jobs/{jobId}/executions")
    public List<ExecutionVO> listHistory(@PathVariable long jobId,
                                         @RequestParam(defaultValue = "20") int limit,
                                         @RequestParam(required = false) Long beforeExecutionId) {
        return executions.listHistory(jobId, new JobPageDTO(limit, beforeExecutionId));
    }

    /** 按正整数编号查询执行。程序输出仅对管理端开放，执行不存在时返回 404。 */
    @GetMapping("/executions/{executionId}")
    public ExecutionDetailVO getExecution(@PathVariable long executionId,
                                           @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        return executions.getExecution(executionId, supplied);
    }

    /** 先核对管理令牌，再按客户端看到的尝试编号提前重试时间。令牌无效时返回 403。 */
    @PostMapping("/executions/{executionId}/retry-now")
    public ExecutionVO retryNow(@PathVariable long executionId,
                                @RequestHeader(value = "X-Admin-Token", required = false) String supplied,
                                @Valid @RequestBody ExecutionRetryDTO request) {
        AdminAccess.require(token, supplied);
        return executions.retryNow(executionId, request);
    }

    /** 取消程序执行时校验管理令牌。重复取消返回原结果，执行已开始或已结束时返回 409。 */
    @PostMapping("/executions/{executionId}/cancel")
    public ExecutionVO cancelExecution(@PathVariable long executionId,
                                       @RequestHeader(value = "X-Admin-Token", required = false) String supplied) {
        return executions.cancelExecution(executionId, supplied);
    }
}
