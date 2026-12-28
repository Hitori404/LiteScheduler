package com.xq.admin.cluster;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.springframework.http.HttpStatus.*;

@Component
class Compose {
    enum Instance {
        A("app-a", 8081), B("app-b", 8082), C("app-c", 8083), D("app-d", 8084), E("app-e", 8085);
        final String service;
        final int port;

        Instance(String service, int port) {
            this.service = service;
            this.port = port;
        }

        static Instance require(String name) {
            for (Instance instance : values()) {
                if (instance.service.equals(name)) return instance;
            }
            throw new ResponseStatusException(BAD_REQUEST, "仅可操作预配置的 app-a 至 app-e");
        }
    }

    enum Action {
        START("start", "starting"), STOP("stop", "stopping"), RESTART("restart", "restarting");
        final String command;
        final String operation;

        Action(String command, String operation) {
            this.command = command;
            this.operation = operation;
        }

        static Action require(String command) {
            for (Action action : values()) {
                if (action.command.equals(command)) return action;
            }
            throw new ResponseStatusException(BAD_REQUEST, "实例动作无效");
        }
    }

    private final String project;

    Compose(@Value("${console.project:}") String project) {
        this.project = project;
    }

    boolean configured() {
        return project.equals("litescheduler-console") || project.equals("litescheduler-it");
    }

    Map<Instance, String> states() {
        String output = run(4, "ps", "--all", "--format", "{{.Service}} {{.State}}");
        var entries = new EnumMap<Instance, String>(Instance.class);
        for (String line : output.lines().toList()) {
            String[] pair = line.strip().split("\\s+");
            if (pair.length != 2) throw unavailable();
            for (Instance instance : Instance.values()) {
                if (!instance.service.equals(pair[0])) continue;
                String state = switch (pair[1]) {
                    case "running" -> "running";
                    case "created", "exited" -> "exited";
                    default -> "unknown";
                };
                if (entries.put(instance, state) != null) throw unavailable();
            }
        }
        return entries;
    }

    void apply(Instance target, Action action) {
        String runner = target.service.replace("app-", "runner-");
        if (action == Action.START) {
            run(45, "up", "-d", "--no-deps", "--no-build", runner, target.service);
        } else {
            run(45, action.command, target.service, runner);
        }
    }

    private String run(int seconds, String... args) {
        if (!configured()) throw unavailable();
        var command = new ArrayList<>(List.of("docker", "compose", "-p", project, "-f", "compose.yaml",
                "-f", "compose.console.yaml", "--profile", "extra"));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("SPRING_DATASOURCE_PASSWORD");
        builder.environment().remove("CONSOLE_TOKEN");
        try {
            Process process = builder.start();
            try {
                var stdout = CompletableFuture.supplyAsync(() -> {
                    try (var stream = process.getInputStream()) {
                        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
                    } catch (IOException ex) {
                        return null;
                    }
                }, Thread::startVirtualThread);
                if (process.waitFor(seconds, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    String result = stdout.join();
                    if (result != null) return result;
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
            // Docker may be absent. Never include arguments or paths in an HTTP error.
        }
        throw unavailable();
    }

    private ResponseStatusException unavailable() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "Docker Compose 暂不可用，请检查演示环境");
    }
}
