package com.xq.admin.query.mapper;

import com.xq.admin.query.bo.QueryScope;
import com.xq.admin.query.bo.StatusCount;
import com.xq.admin.query.dto.ExecutionQueryDTO;
import com.xq.admin.query.dto.JobQueryDTO;
import com.xq.admin.query.dto.MessageQueryDTO;
import com.xq.admin.query.vo.AttemptVO;
import com.xq.admin.query.vo.ExecutionVO;
import com.xq.admin.query.vo.HistoryEntryVO;
import com.xq.admin.query.vo.JobVO;
import com.xq.admin.query.vo.MessageVO;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Optional;

/** 跨表只读投影，所有查询均由调用服务管理同一只读事务。 */
@Mapper
public interface QueryMapper {
    /** 返回应用批次、名称、编号与启停条件后的计划数。 */
    long countJobs(@Param("scope") QueryScope scope, @Param("query") JobQueryDTO query);

    /** 从非负偏移量开始按编号升序读取计划。 */
    List<JobVO> listJobs(@Param("scope") QueryScope scope, @Param("query") JobQueryDTO query,
                         @Param("offset") long offset);

    /** 判断正整数编号对应的计划是否存在。 */
    boolean existsJob(@Param("jobId") long jobId);

    /** 按执行编号倒序续查，首屏游标为空，不重复读取游标所在记录。 */
    List<HistoryEntryVO> listHistory(@Param("jobId") long jobId, @Param("limit") int limit,
                                     @Param("beforeExecutionId") Long beforeExecutionId);

    /** 统计匹配的执行记录，同一执行命中多个尝试也只计一次。 */
    long countExecutions(@Param("scope") QueryScope scope, @Param("query") ExecutionQueryDTO query);

    /** 从非负偏移量开始按计划时间、执行编号倒序读取。 */
    List<ExecutionVO> listExecutions(@Param("scope") QueryScope scope, @Param("query") ExecutionQueryDTO query,
                                     @Param("offset") long offset);

    /** 查询单条执行及其最近错误，不存在时返回空。 */
    Optional<ExecutionVO> getExecution(@Param("executionId") long executionId);

    /** 按尝试编号升序读取单次执行的尝试和关联消息编号。 */
    List<AttemptVO> listAttempts(@Param("executionId") long executionId);

    /** 统计批次、时间、状态及各编号匹配的待发消息。 */
    long countMessages(@Param("scope") QueryScope scope, @Param("query") MessageQueryDTO query);

    /** 从非负偏移量开始按消息编号倒序读取。 */
    List<MessageVO> listMessages(@Param("scope") QueryScope scope, @Param("query") MessageQueryDTO query,
                                 @Param("offset") long offset);

    /** 按相对查询起点的整秒桶宽和状态统计非空桶。 */
    List<StatusCount> countByBucket(@Param("scope") QueryScope scope, @Param("seconds") int seconds);

    /** 统计所选批次范围内的计划数，独立于执行时间区间。 */
    long countAllJobs(@Param("scope") QueryScope scope);

    /** 统计所选批次范围内当前等待重试的执行数。 */
    long countRetryWaiting(@Param("scope") QueryScope scope);

    /** 返回时间区间内最新的十条执行，排序同执行列表。 */
    List<ExecutionVO> listRecentExecutions(@Param("scope") QueryScope scope);
}
