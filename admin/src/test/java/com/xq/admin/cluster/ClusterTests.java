package com.xq.admin.cluster;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:mysql://127.0.0.1:1/unavailable",
        "spring.datasource.hikari.connection-timeout=400", "console.project=unconfigured"})
@AutoConfigureMockMvc
class ClusterTests {
    @Autowired MockMvc http;

    @Test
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
