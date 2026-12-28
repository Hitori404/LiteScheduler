package com.xq.litescheduler.executor;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.xq.litescheduler.program.service.ProgramService;
import com.xq.litescheduler.program.ScriptUpload;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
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
import java.util.UUID;
import java.util.function.LongSupplier;

/** 每次尝试只提交一次。通道断开后不重新提交，也不把存储位置或管理凭据发给运行容器。 */
@Component
@ConditionalOnProperty(name = {"litescheduler.programs.endpoint", "litescheduler.programs.runner"})
public class ProgramRunner {
    private final ProgramService programs;
    private final ObjectMapper json;
    private final UnixDomainSocketAddress socket;

    /** 仅向监督进程发送入口名称、已核验长度、调用参数和可选的本次暂存标识。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record ScriptMetadata(String name, long size, JsonNode arguments, UUID stageId) {
    }

    /** 使用程序登记服务取件，通过配置的本机 Unix 域套接字联系监督进程。 */
    public ProgramRunner(ProgramService programs, ObjectMapper json,
                         @Value("${litescheduler.programs.runner}") String socket) {
        this.programs = programs;
        this.json = json;
        this.socket = UnixDomainSocketAddress.of(socket);
    }

    /** 仅在空闲监督进程应答后返回 true；连接或探测失败时交由后续投递处理。 */
    public boolean ready() {
        // 仅 connect 成功也可能只是排入内核队列。零期限探测必须得到空闲监督进程的应答。
        try (SocketChannel channel = SocketChannel.open(StandardProtocolFamily.UNIX);
             Selector selector = Selector.open()) {
            channel.configureBlocking(false);
            if (!channel.connect(socket)) {
                channel.register(selector, SelectionKey.OP_CONNECT);
                if (selector.select(250) == 0 || !channel.finishConnect()) {
                    return false;
                }
                selector.selectedKeys().clear();
            }
            if (channel.write(ByteBuffer.allocate(Long.BYTES)) != Long.BYTES) {
                return false;
            }
            channel.register(selector, SelectionKey.OP_READ);
            ByteBuffer answer = ByteBuffer.allocate(1);
            return selector.select(250) > 0 && channel.read(answer) == 1 && answer.get(0) == 'R';
        } catch (IOException unavailable) {
            return false;
        }
    }

    /**
     * 取回已核验的脚本并提交一次。进程退出前断开连接时由监督进程回收本轮运行。
     *
     * @param job 包含资源编号与冻结参数的执行快照
     * @param lease 最近确认的租约截止时刻，单位为 UTC 毫秒
     * @param confirmStart 程序启动前复核数据库租约并返回截止时刻
     * @return 程序实际退出码及起止时间
     * @throws IllegalArgumentException 资源或入口无效，不应重试
     * @throws IllegalStateException 取件、通信或启动授权失败
     */
    public ProgramResult run(JobExecution job, LongSupplier lease, LongSupplier confirmStart) {
        try (SocketChannel connection = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            try (ScriptUpload script = programs.fetch(job.resourceId())) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("取件后执行已取消");
                }
                connection.connect(socket);
                DataOutputStream out = new DataOutputStream(Channels.newOutputStream(connection));
                ScriptMetadata fields = new ScriptMetadata(script.fileName(), script.sizeBytes(),
                        json.readTree(job.programArguments()), job.stageId());
                byte[] meta = json.writeValueAsBytes(fields);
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
            throw new IllegalStateException("脚本取件或运行容器通信中断", failure);
        }
    }

    // 大端 64 位 UTC 毫秒。G 在语法检查后请求一次启动许可，? 只读取最近一次已确认的期限。
    private ProgramResult result(SocketChannel connection, LongSupplier lease, LongSupplier confirmStart)
            throws IOException {
        DataInputStream in = new DataInputStream(Channels.newInputStream(connection));
        DataOutputStream out = new DataOutputStream(Channels.newOutputStream(connection));
        boolean started = false;
        while (true) {
            switch (in.read()) {
                case '?' -> out.writeLong(lease.getAsLong());
                case 'G' -> {
                    if (started) {
                        throw new IOException("运行容器重复申请启动");
                    }
                    long expires = confirmStart.getAsLong();
                    if (expires <= System.currentTimeMillis() || Thread.currentThread().isInterrupted()) {
                        throw new IllegalStateException("启动前执行租约失效");
                    }
                    out.writeLong(expires);
                    started = true;
                }
                case '!' -> {
                    JsonNode response = json.readTree(in.readNBytes(4096));
                    if ("INVALID_ENTRY".equals(response.path("error").asString(""))) {
                        throw new IllegalArgumentException("Python 程序入口无效，请检查语法");
                    }
                    if (!started || !response.path("exitCode").isIntegralNumber()
                            || !response.path("startedAt").isIntegralNumber()
                            || !response.path("endedAt").isIntegralNumber()) {
                        throw new IOException("运行容器返回的进程结果不完整");
                    }
                    return json.treeToValue(response, ProgramResult.class);
                }
                default -> throw new IOException();
            }
        }
    }
}
