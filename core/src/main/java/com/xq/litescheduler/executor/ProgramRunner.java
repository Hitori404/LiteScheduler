package com.xq.litescheduler.executor;

import com.xq.litescheduler.program.ProgramRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.function.LongSupplier;

/** 每次尝试只提交一次。通道断开后不重新提交，也不把存储位置或管理凭据发给运行容器。 */
@Component
@ConditionalOnProperty(name = {"litescheduler.programs.endpoint", "litescheduler.programs.runner"})
public class ProgramRunner {
    private final ProgramRegistry programs;
    private final ObjectMapper json;
    private final UnixDomainSocketAddress socket;

    public ProgramRunner(ProgramRegistry programs, ObjectMapper json,
                         @Value("${litescheduler.programs.runner}") String socket) {
        this.programs = programs;
        this.json = json;
        this.socket = UnixDomainSocketAddress.of(socket);
    }

    public boolean ready() {
        // 仅 connect 成功也可能只是排入内核队列。零期限探测必须得到空闲监督进程的应答。
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
             var selector = Selector.open()) {
            channel.configureBlocking(false);
            if (!channel.connect(socket)) {
                channel.register(selector, SelectionKey.OP_CONNECT);
                if (selector.select(250) == 0 || !channel.finishConnect()) return false;
                selector.selectedKeys().clear();
            }
            if (channel.write(ByteBuffer.allocate(Long.BYTES)) != Long.BYTES) return false;
            channel.register(selector, SelectionKey.OP_READ);
            var answer = ByteBuffer.allocate(1);
            return selector.select(250) > 0 && channel.read(answer) == 1 && answer.get(0) == 'R';
        } catch (IOException unavailable) {
            return false;
        }
    }

    public ProgramResult run(JobExecution job, LongSupplier lease, LongSupplier confirmStart) {
        try (var connection = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            try (var script = programs.fetch(job.resourceId())) {
                if (Thread.currentThread().isInterrupted()) throw new IOException();
                connection.connect(socket);
                var out = new DataOutputStream(Channels.newOutputStream(connection));
                var fields = new HashMap<String, Object>();
                fields.put("name", script.fileName());
                fields.put("size", script.sizeBytes());
                fields.put("arguments", json.readTree(job.programArguments()));
                if (job.stageId() != null) fields.put("stageId", job.stageId());
                var meta = json.writeValueAsBytes(fields);
                out.writeLong(lease.getAsLong());
                out.writeInt(meta.length);
                out.write(meta);
                Files.copy(script.path(), out);
            }
            return result(connection, lease, confirmStart);
        } catch (IllegalArgumentException permanent) {
            throw permanent;
        } catch (IllegalStateException temporary) {
            throw temporary;
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("脚本取件或运行容器通信中断");
        }
    }

    // 大端 64 位 UTC 毫秒。G 在语法检查后请求一次启动许可，? 只读取最近一次已确认的期限。
    private ProgramResult result(SocketChannel connection, LongSupplier lease, LongSupplier confirmStart)
            throws IOException {
        var in = new DataInputStream(Channels.newInputStream(connection));
        var out = new DataOutputStream(Channels.newOutputStream(connection));
        boolean started = false;
        while (true) {
            switch (in.read()) {
                case '?' -> out.writeLong(lease.getAsLong());
                case 'G' -> {
                    if (started) throw new IOException();
                    long expires = confirmStart.getAsLong();
                    if (expires <= System.currentTimeMillis() || Thread.currentThread().isInterrupted()) {
                        throw new IllegalStateException("启动前执行租约失效");
                    }
                    out.writeLong(expires);
                    started = true;
                }
                case '!' -> {
                    var response = json.readTree(in.readNBytes(4096));
                    if ("INVALID_ENTRY".equals(response.path("error").asString(""))) {
                        throw new IllegalArgumentException("Python 程序入口无效，请检查语法");
                    }
                    if (!started || !response.path("exitCode").isIntegralNumber()
                            || !response.path("startedAt").isIntegralNumber()
                            || !response.path("endedAt").isIntegralNumber()) throw new IOException();
                    return json.treeToValue(response, ProgramResult.class);
                }
                default -> throw new IOException();
            }
        }
    }
}
