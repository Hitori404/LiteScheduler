package com.xq.admin.cluster;

import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static com.xq.admin.cluster.Compose.Instance;

@Component
class InstanceProbes {
    static final String QUEUE = "lite-scheduler.execution";

    record Probe(boolean reachable, Boolean ready, String nodeId, String executorId,
                 String consumerState, Long readyMessages) {}
    private record Reply(int status, JsonNode body) {}

    private final ObjectMapper json;
    private final HttpClient client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(450)).build();

    InstanceProbes(ObjectMapper json) {
        this.json = json;
    }

    Map<Instance, Probe> sample(boolean readyCheck) {
        var pending = new EnumMap<Instance, CompletableFuture<Probe>>(Instance.class);
        for (Instance instance : Instance.values()) {
            pending.put(instance, CompletableFuture.supplyAsync(() -> probe(instance, readyCheck),
                    Thread::startVirtualThread));
        }
        var probes = new EnumMap<Instance, Probe>(Instance.class);
        pending.forEach((key, task) -> probes.put(key, task.join()));
        return probes;
    }

    Probe probe(Instance instance, boolean readyCheck) {
        var runtime = CompletableFuture.supplyAsync(() -> get(instance, "/runtime"), Thread::startVirtualThread);
        var readiness = readyCheck ? get(instance, "/ready") : new Reply(0, json.missingNode());
        var info = runtime.join();
        String readyId = readiness.body.path("nodeId").asString(null);
        String runtimeId = info.body.path("nodeId").asString(null);
        boolean current = info.status == 200 && runtimeId != null
                && (readyId == null || readyId.equals(runtimeId)) && QUEUE.equals(info.body.path("queue").asString(null));
        boolean reachable = readiness.status != 0 || info.status != 0;
        Boolean ready = readiness.status == 0 ? null : readiness.status == 200 && readyId != null
                && (runtimeId == null || readyId.equals(runtimeId));
        JsonNode count = info.body.path("readyMessages");
        return new Probe(reachable, ready, readyId == null ? runtimeId : readyId,
                current ? info.body.path("executorId").asString(null) : null,
                current ? info.body.path("consumerState").asString(null) : null,
                current && count.isIntegralNumber() && count.asLong() >= 0 ? count.asLong() : null);
    }

    private Reply get(Instance instance, String path) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + instance.port + path))
                .timeout(Duration.ofMillis(1100)).build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            JsonNode body = response.statusCode() == 200 ? json.readTree(response.body()) : json.missingNode();
            return new Reply(response.statusCode(), body);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException | JacksonException ignored) {
            // A failed probe must not erase the other instances' samples.
        }
        return new Reply(0, json.missingNode());
    }
}
