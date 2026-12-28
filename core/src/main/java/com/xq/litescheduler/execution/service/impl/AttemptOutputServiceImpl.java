package com.xq.litescheduler.execution.service.impl;

import com.xq.litescheduler.api.AttemptOutput;
import com.xq.litescheduler.execution.convert.ExecutionConverter;
import com.xq.litescheduler.execution.mapper.ExecutionManagementMapper;
import com.xq.litescheduler.execution.service.AttemptOutputService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 分别批量查询收集状态和文件，避免逐次尝试访问数据库。 */
@Service
@RequiredArgsConstructor
public class AttemptOutputServiceImpl implements AttemptOutputService {
    private final ExecutionManagementMapper mapper;
    private final ExecutionConverter converter;

    /** {@inheritDoc} */
    @Override
    @Transactional(readOnly = true)
    public List<AttemptOutput> listOutputs(long executionId) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        List<ExecutionManagementMapper.OutputState> states = mapper.listOutputStates(executionId);
        if (states.isEmpty()) {
            return List.of();
        }
        Map<Integer, List<AttemptOutput.FileView>> files = new HashMap<>();
        for (ExecutionManagementMapper.OutputFile file : mapper.listOutputFiles(executionId, now)) {
            files.computeIfAbsent(file.attemptNo(), key -> new ArrayList<>()).add(converter.toFileView(file));
        }
        List<AttemptOutput> outputs = new ArrayList<>(states.size());
        for (ExecutionManagementMapper.OutputState state : states) {
            outputs.add(new AttemptOutput(state.attemptNo(), state.collecting(), state.reason(),
                    files.getOrDefault(state.attemptNo(), List.of())));
        }
        return outputs;
    }
}
