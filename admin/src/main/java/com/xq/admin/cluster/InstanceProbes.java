package com.xq.admin.cluster;

import com.xq.admin.common.TraceContext;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static com.xq.admin.cluster.Compose.Instance;

/** 按预配置端口采集就绪状态与运行指标，单个节点失败不影响其他节点。 */
@Component
public class InstanceProbes {
    /** 运行指标必须来自约定的执行队列，避免误读其他服务的消息数。 */
    public static final String QUEUE = "lite-scheduler.execution";

    /** 同一实例的采样，未获取的状态和计数保留空值。 */
    public record Probe(boolean reachable, Boolean ready, String nodeId, String executorId,
                 String consumerState, Long readyMessages) {}
    private record Reply(int status, JsonNode body) {
        String readyNodeId() {
            JsonNode id = body.path("nodeId");
            return status == 200 && id.isString() && !id.asString().isBlank() ? id.asString() : null;
        }
    }

    private final ObjectMapper json;
    private final List<Integer> ports;
    private final HttpClient client = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(450)).build();

    @Autowired
    InstanceProbes(ObjectMapper json) {
        this(json, Stream.of(Instance.values()).map(instance -> instance.port).toList());
    }

    /** 使用给定端口顺序探测本机节点，复制端口列表以避免外部修改。 */
    public InstanceProbes(ObjectMapper json, List<Integer> ports) {
        this.json = json;
        this.ports = List.copyOf(ports);
    }

    /** 按预配置顺序逐个探测，调用方取得可用实例后即可停止。 */
    public Stream<String> readyInstances() {
        return ports.stream().map(InstanceProbes::baseUrl)
                .takeWhile(base -> !Thread.currentThread().isInterrupted())
                .filter(base -> get(base + "/ready", 900).readyNodeId() != null);
    }

    private static String baseUrl(int port) {
        return "http://127.0.0.1:" + port;
    }

    /** 并行探测所有固定节点，按槽位顺序合并。 */
    public Map<Instance, Probe> sample(boolean readyCheck) {
        EnumMap<Instance, CompletableFuture<Probe>> pending = new EnumMap<>(Instance.class);
        for (Instance instance : Instance.values()) {
            pending.put(instance, CompletableFuture.supplyAsync(() -> probe(instance, readyCheck),
                    TraceContext::start));
        }
        EnumMap<Instance, Probe> probes = new EnumMap<>(Instance.class);
        pending.forEach((key, task) -> probes.put(key, task.join()));
        return probes;
    }

    /** 核对就绪端点和运行端点的节点身份，避免混用重启前后的数据。 */
    public Probe probe(Instance instance, boolean readyCheck) {
        String base = baseUrl(instance.port);
        CompletableFuture<Reply> runtime = CompletableFuture.supplyAsync(() -> get(base + "/runtime", 1100), TraceContext::start);
        Reply readiness = readyCheck ? get(base + "/ready", 1100) : new Reply(0, json.missingNode());
        Reply info = runtime.join();
        String readyId = readiness.readyNodeId();
        String runtimeId = info.body.path("nodeId").asString(null);
        boolean current = info.status == 200 && runtimeId != null
                && (readyId == null || readyId.equals(runtimeId)) && QUEUE.equals(info.body.path("queue").asString(null));
        boolean reachable = readiness.status != 0 || info.status != 0;
        Boolean ready = readiness.status == 0 ? null : readyId != null
                && (runtimeId == null || readyId.equals(runtimeId));
        JsonNode count = info.body.path("readyMessages");
        return new Probe(reachable, ready, readyId == null ? runtimeId : readyId,
                current ? info.body.path("executorId").asString(null) : null,
                current ? info.body.path("consumerState").asString(null) : null,
                current && count.isIntegralNumber() && count.asLong() >= 0 ? count.asLong() : null);
    }

    private Reply get(String url, int timeoutMillis) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMillis(timeoutMillis)).build();
        try {
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            JsonNode body = response.statusCode() == 200 ? json.readTree(response.body()) : json.missingNode();
            return new Reply(response.statusCode(), body);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException | JacksonException ignored) {
            // 单个端口不可用时保留其他实例的采样结果。
        }
        return new Reply(0, json.missingNode());
    }
}
