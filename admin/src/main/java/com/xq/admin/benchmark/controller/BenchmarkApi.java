package com.xq.admin.benchmark.controller;

import com.xq.admin.benchmark.dto.BenchmarkCreateDTO;
import com.xq.admin.benchmark.dto.ReportQueryDTO;
import com.xq.admin.benchmark.service.BenchmarkService;
import com.xq.admin.benchmark.vo.ReportPageVO;
import com.xq.admin.common.TraceContext;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

/** 压测 HTTP 入口。延续控制台的动态报告、状态码和 SSE 事件协议。 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
class BenchmarkApi {
    private final BenchmarkService service;

    /** 受理压测，返回初始状态供客户端追踪。 */
    @PostMapping("/benchmarks")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> start(@Valid @RequestBody BenchmarkCreateDTO request) {
        return service.start(request);
    }

    /** 按运行编号读取当前快照或已完成的报告。 */
    @GetMapping("/benchmarks/{id}")
    Map<String, Object> snapshot(@PathVariable UUID id) {
        return service.snapshot(id);
    }

    /** 查询对应模式的在途实验。 */
    @GetMapping("/benchmarks")
    Map<String, Object> active(@RequestParam String mode) {
        return service.active(mode);
    }

    /** 提交停止请求，返回受理时的状态。 */
    @PostMapping("/benchmarks/{id}/stop")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Map<String, Object> stop(@PathVariable UUID id) {
        return service.stop(id);
    }

    /** 在建立事件流前核实运行编号，让不存在的记录仍返回普通 HTTP 错误。 */
    @GetMapping(value = "/benchmarks/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@PathVariable UUID id) {
        Map<String, Object> initial = service.snapshot(id);
        SseEmitter stream = new SseEmitter(0L);
        TraceContext.start(() -> sendEvents(id, initial, stream));
        return stream;
    }

    private void sendEvents(UUID id, Map<String, Object> event, SseEmitter stream) {
        try {
            Object last = null;
            while (event != null) {
                Object sequence = event.get("sequence");
                if (sequence.equals(last)) {
                    stream.send(SseEmitter.event().comment("ping"));
                } else {
                    stream.send(SseEmitter.event().id(sequence.toString()).data(event));
                }
                if (event.containsKey("finishedAt")) {
                    break;
                }
                last = sequence;
                event = service.awaitSnapshot(id, sequence).orElse(null);
            }
            stream.complete();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            stream.completeWithError(interrupted);
        } catch (IOException | RuntimeException closed) {
            stream.completeWithError(closed);
        }
    }

    /** 分页读取报告摘要。 */
    @GetMapping("/reports")
    ReportPageVO list(@ModelAttribute ReportQueryDTO query) {
        return service.list(query);
    }

    /** 读取报告明细与实时清理条件。 */
    @GetMapping("/reports/{id}")
    Map<String, Object> report(@PathVariable UUID id) {
        return service.report(id);
    }

    /** 仅清理通过报告校验的批次明细。 */
    @DeleteMapping("/batches/{id}/details")
    Map<String, Object> clean(@PathVariable UUID id) {
        return service.clean(id);
    }
}
