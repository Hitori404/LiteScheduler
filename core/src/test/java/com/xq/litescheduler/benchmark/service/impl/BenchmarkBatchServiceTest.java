package com.xq.litescheduler.benchmark.service.impl;

import com.xq.litescheduler.api.ApiErrors;
import com.xq.litescheduler.benchmark.controller.BenchmarkBatchApi;
import com.xq.litescheduler.benchmark.convert.BenchmarkBatchConverter;
import com.xq.litescheduler.benchmark.mapper.BenchmarkBatchMapper;
import com.xq.litescheduler.benchmark.mapper.BenchmarkBatchMapper.Batch;
import com.xq.litescheduler.benchmark.mapper.BenchmarkBatchMapper.Counts;
import com.xq.litescheduler.benchmark.vo.BatchCleanupVO;
import com.xq.litescheduler.job.ScheduleTime;
import com.xq.litescheduler.job.mapper.ScheduleTimeMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.mockito.InOrder;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 真实的请求绑定、服务与 MapStruct 回执转换。数据库时钟和持久化使用替身。 */
class BenchmarkBatchServiceTest {
    private static final String ID = "7307d540-d6e7-4efc-9fc3-dadbe3ab27f9";
    private static final String CRON = "0 0 8 * * *";
    private static final String REQUEST = """
            {"runId":"%s","count":1,"cronExpression":"%s"}
            """.formatted(ID, CRON);
    private static final LocalDateTime FIRST = LocalDateTime.of(2026, 1, 2, 0, 0);

    private final BenchmarkBatchMapper mapper = mock(BenchmarkBatchMapper.class);
    private final ScheduleTimeMapper time = mock(ScheduleTimeMapper.class);
    private final BenchmarkBatchConverter converter = Mappers.getMapper(BenchmarkBatchConverter.class);
    private final BenchmarkBatchServiceImpl service = new BenchmarkBatchServiceImpl(
            mapper, converter, new ScheduleTime(time), "batch-test");
    private final MockMvc http = MockMvcBuilders.standaloneSetup(new BenchmarkBatchApi(service))
            .setControllerAdvice(new ApiErrors()).build();

    @Test
    @DisplayName("先鉴权再校验参数，拒绝数字字符串、多余字段及无报告证明的清理")
    void rejectsInvalidRequestsBeforeQuerying() throws Exception {
        String textCount = REQUEST.replace(":1,", ":\"1\",");
        http.perform(post("/benchmark-batches").contentType(MediaType.APPLICATION_JSON).content(textCount))
                .andExpect(status().isForbidden());
        for (String invalid : List.of(textCount, REQUEST.replace("}", ",\"jobId\":1}"))) {
            http.perform(post("/benchmark-batches").header("X-Admin-Token", "batch-test")
                            .contentType(MediaType.APPLICATION_JSON).content(invalid))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.detail").value("请提供运行编号、1 至 500 个任务和六段 Cron"));
        }
        http.perform(delete("/benchmark-batches/{id}/details", ID).header("X-Admin-Token", "batch-test"))
                .andExpect(status().isConflict());
        verifyNoInteractions(mapper, time);
    }

    @Test
    @DisplayName("登记回执保留字符串计划编号，按上海 Cron 计算并返回 UTC 触发时间")
    void registrationPreservesStringIdentifiersAndUtcTime() throws Exception {
        when(time.getUtcTime()).thenReturn(FIRST.minusHours(1));
        when(mapper.lockBatch(ID)).thenReturn(Optional.of(new Batch(1, CRON, FIRST, null, null)));
        when(mapper.listJobIds(ID)).thenReturn(List.of("9007199254740993"));

        http.perform(post("/benchmark-batches").header("X-Admin-Token", "batch-test")
                        .contentType(MediaType.APPLICATION_JSON).content(REQUEST))
                .andExpect(status().isOk()).andExpect(jsonPath("$.batchId").value(ID))
                .andExpect(jsonPath("$.registered").value(1)).andExpect(jsonPath("$.stopped").value(false))
                .andExpect(jsonPath("$.jobIds[0]").value("9007199254740993"))
                .andExpect(jsonPath("$.firstFireTime").value("2026-01-02T00:00:00Z"));

        InOrder order = inOrder(mapper);
        order.verify(mapper).register(ID, 1, CRON, FIRST);
        order.verify(mapper).lockBatch(ID);
        order.verify(mapper).listJobIds(ID);
    }

    @Test
    @DisplayName("锁定批次并暂停全部计划后复核截止时间，重复暂停只读取原结果")
    void repeatedStopUsesTheFirstCutoff() throws Exception {
        Batch active = new Batch(1, CRON, FIRST, null, null);
        Batch stopped = new Batch(1, CRON, FIRST, FIRST.plusSeconds(3), null);
        when(mapper.lockBatch(ID)).thenReturn(Optional.of(active)).thenReturn(Optional.of(stopped));
        when(mapper.pauseJobs(ID)).thenReturn(1);
        when(mapper.countRemaining(ID)).thenReturn(2L);

        for (int i = 0; i < 2; i++) {
            http.perform(post("/benchmark-batches/{id}/stop", ID).header("X-Admin-Token", "batch-test"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.paused").value(1))
                    .andExpect(jsonPath("$.remaining").value(2))
                    .andExpect(jsonPath("$.stoppedAt").value("2026-01-02T00:00:03Z"));
        }
        InOrder order = inOrder(mapper);
        order.verify(mapper).lockBatch(ID);
        order.verify(mapper).pauseJobs(ID);
        order.verify(mapper).markStopped(ID);
        order.verify(mapper).lockBatch(ID);
        order.verify(mapper).countRemaining(ID);
        order.verify(mapper).lockBatch(ID);
        order.verify(mapper).countRemaining(ID);
        order.verifyNoMoreInteractions();
    }

    @Test
    @DisplayName("清理回执保留批次与报告编号，并逐项映射真实删除计数")
    void cleanupMapsEveryCount() {
        BatchCleanupVO result = converter.cleaned(ID, false, new Counts(2, 3, 5, 7));
        assertThat(result).isEqualTo(new BatchCleanupVO(ID, ID, true, false, new BatchCleanupVO.Counts(2, 3, 5, 7)));
    }
}
