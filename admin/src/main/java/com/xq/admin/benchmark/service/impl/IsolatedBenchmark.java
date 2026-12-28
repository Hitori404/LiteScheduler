package com.xq.admin.benchmark.service.impl;

import com.xq.admin.benchmark.dto.BenchmarkCreateDTO;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import java.io.BufferedReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 以最小环境变量集运行隔离压测脚本，通过关闭标准输入请求脚本回收资源。 */
@Slf4j
@Component
class IsolatedBenchmark {
    private final ObjectMapper json;
    private final ReportStore reports;
    private final String script;
    private volatile Process child;
    private volatile Run owner;
    private volatile CountDownLatch finished = new CountDownLatch(0);

    IsolatedBenchmark(ObjectMapper json, ReportStore reports,
                      @Value("${console.benchmark-script:deploy/benchmark.py}") String script) {
        this.json = json;
        this.reports = reports;
        this.script = script;
    }

    private List<String> python() throws InterruptedException, IOException {
        List<List<String>> candidates = System.getProperty("os.name").startsWith("Windows")
                ? List.of(List.of("py", "-3"), List.of("python"))
                : List.of(List.of("python3"), List.of("python"));
        for (List<String> candidate : candidates) {
            ArrayList<String> check = new ArrayList<>(candidate);
            check.addAll(List.of("-I", "-c", "import sys; sys.exit(sys.version_info < (3, 9))"));
            try {
                Process process = builder(check).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                } else if (process.exitValue() == 0) {
                    return candidate;
                }
            } catch (IOException unavailable) {
                log.debug("Python 启动器不可用，继续尝试下一个候选");
            }
        }
        throw new IOException("Python 3.9+ required");
    }

    private Process launch(Run run) throws IOException, InterruptedException {
        Path output = reports.home.resolve("experiments").resolve(run.id);
        Files.createDirectories(output.getParent());
        ArrayList<String> command = new ArrayList<>(python());
        command.addAll(List.of("-u", "-X", "utf8", script, "--no-build", "--events", "--output", output.toString()));
        BenchmarkCreateDTO params = run.parameters;
        command.addAll(List.of("--count", params.count().toString(), "--seconds", params.seconds().toString(),
                "--rounds", params.rounds().toString(), "--timeout", params.timeout().toString(), "--intervals"));
        for (Integer delay : params.intervals()) {
            command.add(delay.toString());
        }
        return builder(command).start();
    }

    private ProcessBuilder builder(List<String> command) {
        ProcessBuilder process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        Map<String, String> env = process.environment();
        env.clear();
        for (String key : List.of("SystemRoot", "PATH", "PATHEXT", "USERPROFILE", "HOME", "APPDATA", "LOCALAPPDATA",
                "TEMP", "TMP", "ProgramFiles", "ProgramData", "COMSPEC", "WINDIR", "XDG_RUNTIME_DIR")) {
            if (System.getenv(key) != null) {
                env.put(key, System.getenv(key));
            }
        }
        env.put("LITE_IMAGE", reports.project + ":console");
        return process;
    }

    void execute(Run run) {
        CountDownLatch done = new CountDownLatch(1);
        finished = done;
        String terminal = "FAILED";
        String error = "隔离压测启动或执行失败，请检查 Docker、镜像和 Python 3.9 或更高版本";
        ArrayList<Map<String, Object>> rounds = new ArrayList<Map<String, Object>>();
        try {
            Process process = launch(run);
            synchronized (this) {
                owner = run;
                child = process;
                if (run.stopRequested) {
                    cancel(run);
                }
            }
            try (BufferedReader output = process.inputReader(UTF_8)) {
                String line;
                while ((line = output.readLine()) != null) {
                    if (!line.startsWith("EVENT ")) {
                        continue;
                    }
                    Map<String, Object> event = json.readValue(line.substring(6), new TypeReference<>() {});
                    String phase = (String) event.remove("phase");
                    boolean finalRound = Boolean.TRUE.equals(event.remove("finalRound"));
                    switch (phase) {
                        case "RUNNING", "WARMUP" -> {
                            if (finalRound && phase.equals("RUNNING")) {
                                rounds.add(new LinkedHashMap<>(event));
                                event.put("rounds", List.copyOf(rounds));
                                if (!Boolean.TRUE.equals(event.get("ok"))) {
                                    error = "隔离实验对账失败";
                                }
                            }
                            if (phase.equals("WARMUP")) {
                                event.keySet().retainAll(Set.of("round", "interval", "shape", "nodes", "due",
                                        "scheduled", "sent", "completed", "backlog"));
                            }
                            if (!finalRound) {
                                event.put("ok", null);
                            }
                            run.update(phase, event);
                        }
                        case "STARTING" -> run.update(phase, event);
                        case "STOPPED" -> terminal = phase;
                        case "CLEANUP_FAILED" -> error = "隔离环境回收失败，请检查 Docker";
                        case "COMPLETED" -> {
                            // 两种负载形态各覆盖两种节点数，预热轮不计入正式报告。
                            int expected = 4 * run.parameters.rounds() * run.parameters.intervals().size();
                            if (rounds.size() == expected && rounds.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok")))) {
                                terminal = phase;
                                run.update("RUNNING", event);
                            }
                        }
                    }
                }
            }
            if (process.waitFor() != 0) {
                terminal = "FAILED";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancel(run);
            terminal = "FAILED";
        } catch (IOException | RuntimeException e) {
            log.error("隔离压测执行失败 runId={} exception={}", run.id, e.getClass().getSimpleName());
            cancel(run);
            terminal = "FAILED";
        } finally {
            child = null;
            run.finish(reports, terminal, switch (terminal) {
                case "FAILED" -> error;
                case "STOPPED" -> "已停止，结果不完整";
                default -> null;
            });
            done.countDown();
        }
    }

    synchronized void cancel(Run run) {
        if (owner != run) {
            return;
        }
        Process process = child;
        if (process != null) {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // 即使输入管道提前关闭，仍等待脚本明确给出清理结果并退出。
                log.debug("隔离压测输入流已关闭");
            }
        }
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        cancel(owner);
        finished.await(100, TimeUnit.SECONDS);
    }
}
