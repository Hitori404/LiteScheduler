package com.xq.admin;

import com.xq.admin.cluster.InstanceProbes;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Iterator;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

/** 按就绪状态选择本机调度节点，写请求发出后即使响应丢失也不能自动重发。 */
@Component
public class SchedulerGateway {
    private final ObjectMapper json;
    private final String token;
    private final InstanceProbes probes;
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofMillis(600)).build();

    /** 管理凭据仅用于服务端指定的内部请求。 */
    public SchedulerGateway(ObjectMapper json, @Value("${console.token:}") String token, InstanceProbes probes) {
        this.json = json;
        this.token = token;
        this.probes = probes;
    }

    /** 内部接口专用。路径由服务端构造，不接受浏览器指定的转发目标或请求头。 */
    public JsonNode call(String method, String path, Object body) {
        if (token.isBlank()) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "管理服务凭据未配置");
        }
        return send(method, path, body, true);
    }

    JsonNode send(String method, String path, Object body, boolean internal) {
        Iterator<String> candidates = probes.readyInstances().iterator();
        while (candidates.hasNext()) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(candidates.next() + path));
            if (internal) {
                request.header("X-Admin-Token", token);
            }
            if (body instanceof InputStream stream) {
                request.header("Content-Type", "application/octet-stream").timeout(Duration.ofMinutes(3))
                        .method(method, HttpRequest.BodyPublishers.ofInputStream(() -> stream));
            } else {
                if (body != null) {
                    request.header("Content-Type", "application/json");
                }
                request.timeout(Duration.ofSeconds(internal ? 24 : 6))
                        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            }
            try {
                HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                int code = response.statusCode();
                if (code >= 400) {
                    throw new ResponseStatusException(HttpStatusCode.valueOf(code), errorDetail(response));
                }
                if (code < 200 || code >= 300 || response.body().length == 0) {
                    throw new ResponseStatusException(BAD_GATEWAY, "调度实例响应异常");
                }
                return json.readTree(response.body());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(BAD_GATEWAY, "请求已中断", e);
            } catch (IOException | JacksonException e) {
                if (!"GET".equals(method)) {
                    throw new ResponseStatusException(BAD_GATEWAY, "未收到有效的调度实例响应", e);
                }
            }
        }
        throw noReadyInstance();
    }

    /** 只将受信任调度实例的附件内容、文件名和长度返回给调用方，传输开始后不切换节点。 */
    void download(String path, HttpServletResponse target) throws IOException {
        if (token.isBlank()) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "管理服务凭据未配置");
        }
        Iterator<String> candidates = probes.readyInstances().iterator();
        while (candidates.hasNext()) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(candidates.next() + path))
                    .timeout(Duration.ofMinutes(2)).header("X-Admin-Token", token).build();
            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(BAD_GATEWAY, "下载已中断", e);
            } catch (IOException unavailable) {
                continue;
            }
            try (InputStream input = response.body()) {
                int code = response.statusCode();
                if (code != 200) {
                    throw new ResponseStatusException(code >= 400 ? HttpStatusCode.valueOf(code) : BAD_GATEWAY,
                            code == 410 ? "文件已过期" : "文件不可用，请刷新详情");
                }
                target.setContentType("application/octet-stream");
                target.setHeader("Content-Disposition", response.headers().firstValue("Content-Disposition")
                        .orElse("attachment"));
                response.headers().firstValueAsLong("Content-Length").ifPresent(target::setContentLengthLong);
                input.transferTo(target.getOutputStream());
                return;
            }
        }
        throw noReadyInstance();
    }

    private ResponseStatusException noReadyInstance() {
        if (Thread.currentThread().isInterrupted()) {
            return new ResponseStatusException(SERVICE_UNAVAILABLE, "就绪检查已中断");
        }
        return new ResponseStatusException(SERVICE_UNAVAILABLE, "暂无就绪的调度实例，请检查集群状态");
    }

    private String errorDetail(HttpResponse<byte[]> response) {
        if (response.statusCode() < 500) {
            try {
                JsonNode detail = json.readTree(response.body()).path("detail");
                if (detail.isString()) {
                    return detail.asString();
                }
            } catch (JacksonException ignored) {
                // 非 JSON 响应仍需保留真实状态码。
            }
        }
        return "调度实例请求失败";
    }
}
