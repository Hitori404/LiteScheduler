package com.xq.admin.cluster;

import com.xq.admin.cluster.enums.ClusterErrorCode;
import com.xq.admin.common.TraceContext;
import com.xq.admin.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 限定本机 Compose 项目、容器和命令，拒绝调用方传入任意参数。 */
@Component
public class Compose {
    /** 控制台可见的固定服务和端口，顺序与槽位一致。 */
    public enum Instance {
        /** 默认实例 A。 */
        A("app-a", 8081),
        /** 默认实例 B。 */
        B("app-b", 8082),
        /** 可按需启动的实例 C。 */
        C("app-c", 8083),
        /** 可按需启动的实例 D。 */
        D("app-d", 8084),
        /** 可按需启动的实例 E。 */
        E("app-e", 8085);

        /** Compose 文件内预定义的服务名。 */
        public final String service;
        /** 用于本机就绪探测的端口。 */
        public final int port;

        Instance(String service, int port) {
            this.service = service;
            this.port = port;
        }

        static Instance require(String name) {
            for (Instance instance : values()) {
                if (instance.service.equals(name)) {
                    return instance;
                }
            }
            throw new BusinessException(ClusterErrorCode.INVALID_TARGET);
        }
    }

    /** 仅允许启动、停止和重启预配置实例。 */
    public enum Action {
        /** 启动指定实例，不构建镜像或操作依赖。 */
        START("start", "starting"),
        /** 停止指定实例。 */
        STOP("stop", "stopping"),
        /** 重启指定实例。 */
        RESTART("restart", "restarting");

        /** 控制台提交的操作名称。 */
        public final String command;
        /** 后台操作进行期间页面使用的状态。 */
        public final String operation;

        Action(String command, String operation) {
            this.command = command;
            this.operation = operation;
        }

        static Action require(String command) {
            for (Action action : values()) {
                if (action.command.equals(command)) {
                    return action;
                }
            }
            throw new BusinessException(ClusterErrorCode.INVALID_ACTION);
        }
    }

    private final String project;

    Compose(@Value("${console.project:}") String project) {
        this.project = project;
    }

    /** 只允许本地演示项目和隔离测试项目控制容器。 */
    public boolean configured() {
        return project.equals("litescheduler-console") || project.equals("litescheduler-it");
    }

    /** 获取预配置容器的当前状态，不能确认时报告服务不可用。 */
    public Map<Instance, String> states() {
        String output = run(4, "ps", "--all", "--format", "{{.Service}} {{.State}}");
        EnumMap<Instance, String> entries = new EnumMap<>(Instance.class);
        for (String line : output.lines().toList()) {
            String[] pair = line.strip().split("\\s+");
            if (pair.length != 2) {
                throw unavailable();
            }
            for (Instance instance : Instance.values()) {
                if (!instance.service.equals(pair[0])) {
                    continue;
                }
                String state = switch (pair[1]) {
                    case "running" -> "running";
                    case "created", "exited" -> "exited";
                    default -> "unknown";
                };
                if (entries.put(instance, state) != null) {
                    throw unavailable();
                }
            }
        }
        return entries;
    }

    /** 执行受限操作，失败或超时后结束子进程并报告错误。 */
    public void apply(Instance target, Action action) {
        String runner = target.service.replace("app-", "runner-");
        if (action == Action.START) {
            run(45, "up", "-d", "--no-deps", "--no-build", runner, target.service);
        } else {
            run(45, action.command, target.service, runner);
        }
    }

    private String run(int seconds, String... args) {
        if (!configured()) {
            throw unavailable();
        }
        ArrayList<String> command = new ArrayList<>(List.of("docker", "compose", "-p", project, "-f", "compose.yaml",
                "-f", "compose.console.yaml", "--profile", "extra"));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("SPRING_DATASOURCE_PASSWORD");
        builder.environment().remove("CONSOLE_TOKEN");
        try {
            Process process = builder.start();
            try {
                CompletableFuture<String> stdout = CompletableFuture.supplyAsync(() -> {
                    try (InputStream stream = process.getInputStream()) {
                        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                    } catch (IOException ex) {
                        return null;
                    }
                }, TraceContext::start);
                if (process.waitFor(seconds, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    String result = stdout.join();
                    if (result != null) {
                        return result;
                    }
                }
            } finally {
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            throw new BusinessException(ClusterErrorCode.COMPOSE_UNAVAILABLE, ignored);
        }
        throw unavailable();
    }

    private BusinessException unavailable() {
        return new BusinessException(ClusterErrorCode.COMPOSE_UNAVAILABLE);
    }
}
