package com.xq.litescheduler.program;

import jakarta.annotation.PreDestroy;
import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.OutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;

/** 对象存储客户端，按登记的字节数和 SHA-256 验证内容，写入响应丢失时只读回核对。 */
@Component
@ConditionalOnProperty(name = "litescheduler.programs.endpoint")
public class ProgramStorage {
    private final S3Client client;

    ProgramStorage(@Value("${litescheduler.programs.endpoint}") URI endpoint,
                   @Value("${litescheduler.programs.access-key}") String accessKey,
                   @Value("${litescheduler.programs.secret-key}") String secretKey) {
        client = S3Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true)
                        .chunkedEncodingEnabled(false).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofMinutes(1))
                        .retryStrategy(r -> r.maxAttempts(1)))
                .build();
    }

    /** 区分内容损坏、确认缺失和临时不可达，避免将短暂故障认作文件丢失。 */
    @Getter
    public enum Verification {
        /** 长度和摘要均匹配。 */
        MATCH(null),
        /** 已取得对象但完整性检查失败。 */
        MISMATCH("程序文件校验失败"),
        /** 确认对象不存在。 */
        MISSING("程序文件未保存，请检查私有存储"),
        /** 暂时无法访问存储。 */
        UNAVAILABLE("程序文件保存或读取失败，请检查私有存储");

        private final String failureReason;

        Verification(String failureReason) {
            this.failureReason = failureReason;
        }
    }

    /** 仅对确认缺失的对象执行一次条件写入，并按同一位置复核内容。 */
    public Verification save(String bucket, String key, ScriptUpload script) {
        try {
            Verification existing = verify(bucket, key, script);
            if (existing != Verification.MISSING) {
                return existing;
            }
            try {
                client.putObject(b -> b.bucket(bucket).key(key).ifNoneMatch("*"), RequestBody.fromFile(script.path()));
            } catch (SdkException uncertain) {
                // 并发提交或写入响应丢失时，仍以原键读回的实际内容为准，不自动重发 PUT。
            }
            return verify(bucket, key, script);
        } catch (SdkException e) {
            return Verification.UNAVAILABLE;
        }
    }

    void delete(String bucket, String key) {
        client.deleteObject(b -> b.bucket(bucket).key(key));
    }

    Verification verify(String bucket, String key, ScriptUpload script) {
        return read(bucket, key, script, OutputStream.nullOutputStream());
    }

    /** 校验和取件使用同一次有界读取，不额外信任对象长度或用户给出的对象位置。 */
    public void download(String bucket, String key, ScriptUpload script) throws IOException {
        try (OutputStream output = Files.newOutputStream(script.path())) {
            switch (read(bucket, key, script, output)) {
                case MATCH -> { }
                case MISSING -> throw new IllegalArgumentException("程序文件缺失");
                case MISMATCH -> throw new IllegalArgumentException("程序文件大小或 SHA-256 校验不符");
                case UNAVAILABLE -> throw new IllegalStateException("程序文件暂时无法读取");
            }
        } catch (SdkException e) {
            throw new IllegalStateException("程序文件暂时无法读取", e);
        }
    }

    private Verification read(String bucket, String key, ScriptUpload script, OutputStream output) {
        GetObjectRequest request = GetObjectRequest.builder().bucket(bucket).key(key).build();
        try {
            return client.getObject(request, (response, body) -> {
                if (response.contentLength() != null && response.contentLength() != script.sizeBytes()) {
                    return Verification.MISMATCH;
                }
                MessageDigest digest = ScriptUpload.digest();
                long size = 0;
                byte[] buffer = new byte[64 * 1024];
                for (int n; (n = body.read(buffer)) != -1;) {
                    if (n > script.sizeBytes() - size) {
                        return Verification.MISMATCH;
                    }
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("取件已中断");
                    }
                    digest.update(buffer, 0, n);
                    output.write(buffer, 0, n);
                    size += n;
                }
                return size == script.sizeBytes() && HexFormat.of().formatHex(digest.digest()).equals(script.sha256())
                        ? Verification.MATCH : Verification.MISMATCH;
            });
        } catch (S3Exception e) {
            if (e.statusCode() == 404 && (e.awsErrorDetails() == null ||
                    !"NoSuchBucket".equals(e.awsErrorDetails().errorCode()))) {
                return Verification.MISSING;
            }
            throw e;
        }
    }

    @PreDestroy
    void close() {
        client.close();
    }
}
