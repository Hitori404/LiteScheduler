package com.xq.admin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证应用在调度集群和数据库不可用时的访问限制与自身就绪状态。 */
@SpringBootTest(properties = "spring.datasource.url=jdbc:mysql://127.0.0.1:1/unavailable")
@AutoConfigureMockMvc
class AdminTests {
    @Test
    @DisplayName("拦截非本机 Host 和来源，允许本机开发页面进入请求校验")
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
    @DisplayName("数据库离线时仍可读取管理端就绪状态和测试项目标志")
    void adminReadinessIsIndependentOfCluster(@Autowired MockMvc http) throws Exception {
        http.perform(get("/api/admin/ready").header("Host", "localhost:8090"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ready").value(true))
                .andExpect(jsonPath("$.testProject").value(false));
    }
}
