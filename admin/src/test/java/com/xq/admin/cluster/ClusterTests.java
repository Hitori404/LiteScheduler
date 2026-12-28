package com.xq.admin.cluster;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 无实际 Docker 项目、数据库离线时，核对监控降级响应和实例操作限制。 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:mysql://127.0.0.1:1/unavailable",
        "spring.datasource.hikari.connection-timeout=400", "console.project=unconfigured"})
@AutoConfigureMockMvc
class ClusterTests {
    private final MockMvc http;

    @Autowired
    ClusterTests(MockMvc http) {
        this.http = http;
    }

    @Test
    @DisplayName("集群不可用时保留未采集的指标为空，并禁用实例操作")
    void unconfiguredDockerAndOfflineDatabaseExposeGapsWithoutEnablingActions() throws Exception {
        http.perform(get("/api/cluster/writable").header("Host", "localhost:8090"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.writable").value(false));
        http.perform(get("/api/cluster").header("Host", "localhost:8090"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.databaseAvailable").value(false))
                .andExpect(jsonPath("$.dockerAvailable").value(false))
                .andExpect(jsonPath("$.instances.length()").value(5))
                .andExpect(jsonPath("$.instances[0].containerState").value("unknown"))
                .andExpect(jsonPath("$.instances[0].allowedActions").isEmpty())
                .andExpect(jsonPath("$.leader").doesNotExist());
        http.perform(get("/api/monitor/queue").header("Host", "localhost:8090"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.databaseAvailable").value(false))
                .andExpect(jsonPath("$.queueAvailable").value(false))
                .andExpect(jsonPath("$.readyMessages").doesNotExist())
                .andExpect(jsonPath("$.pending").doesNotExist());
    }

    @Test
    @DisplayName("拒绝未登记的目标、额外参数和未确认的停机请求")
    void rejectsArbitraryTargetsParametersAndMissingConfirmation() throws Exception {
        for (String body : new String[]{"{}", "{\"action\":\"kill\"}", "{\"action\":\"stop\"}",
                "{\"action\":\"start\",\"command\":\"up\"}", "{\"action\":1}"}) {
            http.perform(post("/api/instances/app-a/actions").header("Host", "localhost:8090")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isBadRequest());
        }
        for (String path : new String[]{"mysql/actions", "app-f/actions", "app-c/actions?port=8086"}) {
            http.perform(post("/api/instances/" + path).header("Host", "localhost:8090")
                    .contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"start\"}"))
                    .andExpect(status().isBadRequest());
        }
        http.perform(post("/api/instances/app-c/actions").header("Host", "localhost:8090")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"action\":\"start\"}"))
                .andExpect(status().isServiceUnavailable());
    }
}
