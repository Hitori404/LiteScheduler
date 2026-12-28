package com.xq.litescheduler.program.service.impl;

import com.xq.litescheduler.program.ProgramStorage;
import com.xq.litescheduler.program.ProgramStorage.Verification;
import com.xq.litescheduler.program.ScriptUpload;
import com.xq.litescheduler.program.mapper.ProgramMapper;
import com.xq.litescheduler.program.mapper.ProgramMapper.Registration;
import com.xq.litescheduler.program.mapper.ProgramMapper.Source;
import com.xq.litescheduler.program.service.ProgramService;
import com.xq.litescheduler.program.vo.ProgramResourceVO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** 先提交唯一登记，再访问对象存储。重发请求复用同一对象位置，存储访问不持有数据库锁。 */
@Service
@ConditionalOnProperty(name = "litescheduler.programs.endpoint")
public class ProgramServiceImpl implements ProgramService {
    private final ProgramMapper mapper;
    private final ProgramStorage storage;
    private final String bucket;

    /** 限定取件使用当前配置的私有脚本桶。 */
    public ProgramServiceImpl(ProgramMapper mapper, ProgramStorage storage,
                              @Value("${litescheduler.programs.bucket}") String bucket) {
        this.mapper = mapper;
        this.storage = storage;
        this.bucket = bucket;
    }

    /** {@inheritDoc} */
    @Override
    public ScriptUpload fetch(long resourceId) throws IOException {
        Source source = mapper.findReady(resourceId)
                .orElseThrow(() -> new IllegalArgumentException("程序资源不存在或不可用"));
        String name = source.entryPoint();
        if (!bucket.equals(source.bucket()) || !source.fileName().equals(name)
                || !ScriptUpload.validName(name) || source.sizeBytes() < 1) {
            throw new IllegalArgumentException("程序入口或登记信息无效");
        }
        ScriptUpload script = new ScriptUpload(source.requestId(), name, Files.createTempFile("lite-run-", ".py"),
                source.sizeBytes(), source.sha256());
        try {
            storage.download(bucket, source.objectKey(), script);
            return script;
        } catch (IOException | RuntimeException failure) {
            script.close();
            throw failure;
        }
    }

    /** {@inheritDoc} */
    @Override
    public ProgramResourceVO register(ScriptUpload script) {
        Registration registration = mapper.find(script.requestId()).orElseGet(() -> reserve(script));
        if (!registration.fileName().equals(script.fileName()) || registration.sizeBytes() != script.sizeBytes()
                || !registration.sha256().equals(script.sha256())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该请求编号已用于其他文件，请核对原提交");
        }
        Verification check = storage.save(registration.bucket(), registration.objectKey(), script);
        if (check == Verification.MATCH) {
            mapper.markReady(script.requestId());
        } else {
            mapper.markFailed(script.requestId(), registration.verificationVersion(),
                    check.getFailureReason(), check != Verification.UNAVAILABLE);
        }
        return mapper.getResource(script.requestId());
    }

    private Registration reserve(ScriptUpload script) {
        String key = "scripts/" + UUID.randomUUID();
        try {
            mapper.reserve(script, bucket, key, LocalDateTime.now(ZoneOffset.UTC).withNano(0));
            return new Registration(script.fileName(), script.sizeBytes(), script.sha256(), bucket, key, 0);
        } catch (DuplicateKeyException collision) {
            return mapper.find(script.requestId()).orElseThrow(() -> collision);
        }
    }
}
