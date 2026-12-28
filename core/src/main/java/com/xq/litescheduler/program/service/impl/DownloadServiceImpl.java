package com.xq.litescheduler.program.service.impl;

import com.xq.litescheduler.program.AttemptFiles;
import com.xq.litescheduler.program.ProgramStorage;
import com.xq.litescheduler.program.ScriptUpload;
import com.xq.litescheduler.program.mapper.DownloadMapper;
import com.xq.litescheduler.program.mapper.DownloadMapper.Registered;
import com.xq.litescheduler.program.service.DownloadService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.GONE;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

/** 按文件类型和编号复核对象位置，先完成校验再返回文件，不在存储访问期间持锁。 */
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "litescheduler.programs.endpoint")
public class DownloadServiceImpl implements DownloadService {
    private final DownloadMapper mapper;
    private final ProgramStorage storage;

    /** {@inheritDoc} */
    @Override
    public ScriptUpload download(long executionId, int attemptNo, UUID fileId) throws IOException {
        String id = fileId.toString();
        Registered item = mapper.find(executionId, attemptNo, id)
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "文件不存在"));
        if (item.expired() || "EXPIRED".equals(item.status())) {
            throw new ResponseStatusException(GONE, "文件已过期");
        }
        if (!"READY".equals(item.status())) {
            throw new ResponseStatusException(CONFLICT, "文件暂不可下载");
        }
        if (!AttemptFiles.bucket(item.kind()).equals(item.bucket())
                || !AttemptFiles.key(fileId).equals(item.objectKey())) {
            throw new ResponseStatusException(CONFLICT, "文件登记异常");
        }
        ScriptUpload copy = new ScriptUpload(id, item.fileName(), Files.createTempFile("lite-file-", ".tmp"),
                item.sizeBytes(), item.sha256());
        try {
            fetch(item, copy);
            if (!mapper.isReady(id).orElse(false)) {
                throw new ResponseStatusException(GONE, "文件已过期");
            }
            return copy;
        } catch (IOException | RuntimeException failure) {
            copy.close();
            throw failure;
        }
    }

    private void fetch(Registered item, ScriptUpload copy) throws IOException {
        try {
            storage.download(item.bucket(), item.objectKey(), copy);
        } catch (IllegalArgumentException missing) {
            mapper.markDamaged(copy.requestId());
            throw new ResponseStatusException(CONFLICT, "文件缺失或校验失败", missing);
        } catch (IllegalStateException unavailable) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "存储暂不可用", unavailable);
        }
    }
}
