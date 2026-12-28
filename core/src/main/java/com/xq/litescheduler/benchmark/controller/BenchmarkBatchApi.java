package com.xq.litescheduler.benchmark.controller;

import com.xq.litescheduler.benchmark.dto.BatchCleanupDTO;
import com.xq.litescheduler.benchmark.dto.BatchRegisterDTO;
import com.xq.litescheduler.benchmark.service.BenchmarkBatchService;
import com.xq.litescheduler.benchmark.vo.BatchCleanupVO;
import com.xq.litescheduler.benchmark.vo.BatchRegistrationVO;
import com.xq.litescheduler.benchmark.vo.BatchStopVO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 仅在管理控制台模式下开放的内部批次写入口，保留既有路由与回执字段。 */
@RestController
@RequestMapping("/benchmark-batches")
@ConditionalOnProperty(name = "litescheduler.console.enabled", havingValue = "true")
@RequiredArgsConstructor
public class BenchmarkBatchApi {
    private final BenchmarkBatchService service;

    /** 按运行编号登记批次，缺少管理凭据时拒绝操作。 */
    @PostMapping
    public BatchRegistrationVO register(@RequestHeader(value = "X-Admin-Token", required = false) String provided,
                                        @Valid @RequestBody BatchRegisterDTO request) {
        return service.register(provided, request);
    }

    /** 暂停本批计划并返回仍在执行的数量。 */
    @PostMapping("/{id}/stop")
    public BatchStopVO stop(@RequestHeader(value = "X-Admin-Token", required = false) String provided,
                            @PathVariable String id) {
        return service.stop(provided, id);
    }

    /** 在服务内校验报告凭据，缺失凭据时仍返回原有的状态冲突。 */
    @DeleteMapping("/{id}/details")
    public BatchCleanupVO clean(@RequestHeader(value = "X-Admin-Token", required = false) String provided,
                                @PathVariable String id, @Valid @RequestBody(required = false) BatchCleanupDTO proof) {
        return service.clean(provided, id, proof);
    }
}
