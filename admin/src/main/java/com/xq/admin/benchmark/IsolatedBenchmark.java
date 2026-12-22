package com.xq.admin.benchmark;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;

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
        var candidates = System.getProperty("os.name").startsWith("Windows")
                ? List.of(List.of("py", "-3"), List.of("python"))
                : List.of(List.of("python3"), List.of("python"));
        for (var candidate : candidates) {
            var check = new ArrayList<>(candidate);
            check.addAll(List.of("-I", "-c", "import sys; sys.exit(sys.version_info < (3, 9))"));
            try {
                var process = builder(check).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
                else if (process.exitValue() == 0) return candidate;
            } catch (IOException unavailable) {
                // The launcher is optional on Windows.
            }
        }
        throw new IOException("Python 3.9+ required");
    }

    private Process launch(Run run) throws IOException, InterruptedException {
        var output = reports.home.resolve("experiments").resolve(run.id);
        Files.createDirectories(output.getParent());
        var command = new ArrayList<>(python());
        command.addAll(List.of("-u", "-X", "utf8", script, "--no-build", "--events", "--output", output.toString()));
        for (var key : List.of("count", "seconds", "rounds", "timeout")) {
            command.add("--" + key);
            command.add(run.parameters.get(key).toString());
        }
        command.add("--intervals");
        for (var delay : (List<?>) run.parameters.get("intervals")) command.add(delay.toString());
        return builder(command).start();
    }

    private ProcessBuilder builder(List<String> command) {
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = process.environment();
        env.clear();
        for (var key : List.of("SystemRoot", "PATH", "PATHEXT", "USERPROFILE", "HOME", "APPDATA", "LOCALAPPDATA",
                "TEMP", "TMP", "ProgramFiles", "ProgramData", "COMSPEC", "WINDIR", "XDG_RUNTIME_DIR")) {
            if (System.getenv(key) != null) env.put(key, System.getenv(key));
        }
        env.put("LITE_IMAGE", reports.project + ":console");
        return process;
    }

    void execute(Run run) {
        var done = new CountDownLatch(1);
        finished = done;
        String terminal = "FAILED";
        String error = "隔离压测启动或执行失败，请检查 Docker、镜像和 Python 3.9 或更高版本";
        var rounds = new ArrayList<Map<String, Object>>();
        try {
            Process process = launch(run);
            synchronized (this) {
                owner = run;
                child = process;
                if (run.stopRequested) cancel(run);
            }
            try (var output = process.inputReader(UTF_8)) {
                String line;
                while ((line = output.readLine()) != null) {
                    if (!line.startsWith("EVENT ")) continue;
                    Map<String, Object> event = json.readValue(line.substring(6), new TypeReference<>() {});
                    String phase = (String) event.remove("phase");
                    boolean finalRound = Boolean.TRUE.equals(event.remove("finalRound"));
                    switch (phase) {
                        case "RUNNING", "WARMUP" -> {
                            if (finalRound && phase.equals("RUNNING")) {
                                rounds.add(new LinkedHashMap<>(event));
                                event.put("rounds", List.copyOf(rounds));
                                if (!Boolean.TRUE.equals(event.get("ok"))) error = "隔离实验对账失败";
                            }
                            if (phase.equals("WARMUP")) {
                                event.keySet().retainAll(Set.of("round", "interval", "shape", "nodes", "due",
                                        "scheduled", "sent", "completed", "backlog"));
                            }
                            if (!finalRound) event.put("ok", null);
                            run.update(phase, event);
                        }
                        case "STARTING" -> run.update(phase, event);
                        case "STOPPED" -> terminal = phase;
                        case "CLEANUP_FAILED" -> error = "隔离环境回收失败，请检查 Docker";
                        case "COMPLETED" -> {
                            int expected = 4 * (int) run.parameters.get("rounds") * ((List<?>) run.parameters.get("intervals")).size();
                            if (rounds.size() == expected && rounds.stream().allMatch(r -> Boolean.TRUE.equals(r.get("ok")))) {
                                terminal = phase;
                                run.update("RUNNING", event);
                            }
                        }
                    }
                }
            }
            if (process.waitFor() != 0) terminal = "FAILED";
        } catch (Exception e) {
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
        if (owner != run) return;
        Process process = child;
        if (process != null) {
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // The reader still waits for an explicit cleanup result and the process exit.
            }
        }
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        cancel(owner);
        finished.await(100, TimeUnit.SECONDS);
    }
}
