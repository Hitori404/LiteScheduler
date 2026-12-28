package com.xq.litescheduler.program;

import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONTENT_TOO_LARGE;

/** 文件名只用于登记。暂存路径由系统生成，读取时同时计数和计算校验值。 */
public record ScriptUpload(String requestId, String fileName, Path path, long sizeBytes, String sha256)
        implements AutoCloseable {

    /** 接收单个有效脚本，按字节限制读取，拒绝空文件和二进制内容，失败时清理已写入的临时文件。 */
    public static ScriptUpload receive(String id, String name, InputStream input, long limit) throws IOException {
        if (id == null || id.length() != 36 || !validId(id)) {
            throw new ResponseStatusException(BAD_REQUEST, "请求编号必须为 UUID");
        }
        if (!validName(name)) {
            throw new ResponseStatusException(BAD_REQUEST, "请提交单个 .py 脚本，文件名不能包含路径或控制字符");
        }
        MessageDigest digest = digest();
        Path path = Files.createTempFile("lite-script-", ".upload");
        long size = 0;
        try (OutputStream out = Files.newOutputStream(path)) {
            byte[] buffer = new byte[64 * 1024];
            for (int n; (n = input.read(buffer)) != -1;) {
                if (n > limit - size) {
                    throw new ResponseStatusException(CONTENT_TOO_LARGE, "脚本超过上传上限 " + limit + " 字节");
                }
                // Python 源文件不允许 NUL。拒绝改名的 ZIP 等二进制文件，无需启动解释器。
                for (int i = 0; i < n; i++) {
                    if (buffer[i] == 0) {
                        throw new ResponseStatusException(BAD_REQUEST, "请提交 Python 源文件");
                    }
                }
                size += n;
                digest.update(buffer, 0, n);
                out.write(buffer, 0, n);
            }
            if (size == 0) {
                throw new ResponseStatusException(BAD_REQUEST, "脚本不能为空");
            }
            return new ScriptUpload(id, name, path, size, HexFormat.of().formatHex(digest.digest()));
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(path);
            throw failure;
        }
    }

    /** 只接受不含路径、控制符且不超过 255 个码点的 .py 文件名。 */
    public static boolean validName(String name) {
        return name != null && name.endsWith(".py") && !name.substring(0, name.length() - 3).isBlank()
                && name.codePointCount(0, name.length()) <= 255 && !name.contains("/") && !name.contains("\\")
                && name.codePoints().noneMatch(Character::isISOControl);
    }

    private static boolean validId(String id) {
        try {
            return UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 删除本次上传或下载创建的临时文件，不关闭调用方提供的输入流。 */
    @Override
    public void close() throws IOException {
        Files.deleteIfExists(path);
    }
}
