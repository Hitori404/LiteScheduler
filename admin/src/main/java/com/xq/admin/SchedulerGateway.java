package com.xq.admin;

import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.List;

import static org.springframework.http.HttpStatus.*;

@Component
public class SchedulerGateway {
    private final ObjectMapper json;
    private final String token;
    private final List<Integer> ports;
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofMillis(600)).build();

    @Autowired
    public SchedulerGateway(ObjectMapper json, @Value("${console.token:}") String token) {
        this(json, token, List.of(8081, 8082, 8083, 8084, 8085));
    }

    SchedulerGateway(ObjectMapper json, String token, List<Integer> ports) {
        this.json = json;
        this.token = token;
        this.ports = ports;
    }

    /** 内部接口专用。路径由服务端构造，不接受浏览器指定的转发目标或请求头。 */
    public JsonNode call(String method, String path, Object body) {
        if (token.isBlank()) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "管理服务凭据未配置");
        }
        return send(method, path, body, true);
    }

    JsonNode send(String method, String path, Object body, boolean internal) {
        for (int port : ports) {
            String base = "http://127.0.0.1:" + port;
            if (!ready(base)) {
                continue;
            }
            var request = HttpRequest.newBuilder(URI.create(base + path));
            if (internal) {
                request.header("X-Admin-Token", token);
            }
            if (body instanceof InputStream stream) {
                request.header("Content-Type", "application/octet-stream").timeout(Duration.ofMinutes(3))
                        .method(method, HttpRequest.BodyPublishers.ofInputStream(() -> stream));
            } else {
                if (body != null) request.header("Content-Type", "application/json");
                request.timeout(Duration.ofSeconds(internal ? 24 : 6))
                        .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            }
            try {
                var response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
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
                throw new ResponseStatusException(BAD_GATEWAY, "请求已中断");
            } catch (IOException | JacksonException e) {
                if (!"GET".equals(method)) {
                    throw new ResponseStatusException(BAD_GATEWAY, "未收到有效的调度实例响应");
                }
            }
        }
        throw new ResponseStatusException(SERVICE_UNAVAILABLE, "暂无就绪的调度实例，请检查集群状态");
    }

    void download(String path, jakarta.servlet.http.HttpServletResponse target) throws IOException {
        if (token.isBlank()) throw new ResponseStatusException(SERVICE_UNAVAILABLE, "管理服务凭据未配置");
        for (int port : ports) {
            String base = "http://127.0.0.1:" + port;
            if (!ready(base)) continue;
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofMinutes(2))
                    .header("X-Admin-Token", token).build();
            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(BAD_GATEWAY, "下载已中断");
            } catch (IOException unavailable) {
                continue;
            }
            try (var input = response.body()) {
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
        throw new ResponseStatusException(SERVICE_UNAVAILABLE, "暂无就绪的调度实例");
    }

    private boolean ready(String base) {
        var request = HttpRequest.newBuilder(URI.create(base + "/ready"))
                .timeout(Duration.ofMillis(900)).build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return response.statusCode() == 200 && json.readTree(response.body()).path("nodeId").isString();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "就绪检查已中断");
        } catch (IOException | JacksonException e) {
            return false;
        }
    }

    private String errorDetail(HttpResponse<byte[]> response) {
        if (response.statusCode() < 500) {
            try {
                var detail = json.readTree(response.body()).path("detail");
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
