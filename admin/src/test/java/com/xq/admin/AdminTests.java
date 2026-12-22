package com.xq.admin;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.beans.factory.annotation.Autowired;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.datasource.url=jdbc:mysql://127.0.0.1:1/unavailable")
@AutoConfigureMockMvc
class AdminTests {
    @Test
    void onlyLocalBrowserOriginsCanSubmitWrites(@Autowired MockMvc http) throws Exception {
        http.perform(post("/api/scheduler/jobs").header("Host", "localhost:8090")
                        .header("Origin", "https://elsewhere.example"))
                .andExpect(status().isForbidden());
        http.perform(post("/api/scheduler/jobs").header("Host", "elsewhere.example:8090"))
                .andExpect(status().isForbidden());
        http.perform(post("/api/scheduler/jobs").header("Host", "127.0.0.1:8090")
                        .header("Origin", "http://localhost:5173"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void adminReadinessIsIndependentOfCluster(@Autowired MockMvc http) throws Exception {
        http.perform(get("/api/admin/ready").header("Host", "localhost:8090"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ready").value(true))
                .andExpect(jsonPath("$.testProject").value(false));
    }
}
