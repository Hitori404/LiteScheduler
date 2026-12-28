package com.xq.litescheduler;

import com.xq.litescheduler.api.ApiErrors;
import com.xq.litescheduler.api.ExecutionApi;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 不依赖数据库即可验证管理令牌先于业务参数校验和执行查询。 */
class RetryAccessTests {
    @Test
    @DisplayName("未配置令牌或令牌不匹配时优先拒绝重试，即使尝试编号格式错误")
    void retryRequiresConfiguredTokenBeforeAccessingExecution() throws Exception {
        for (String token : new String[]{"", "configured"}) {
            MockMvc http = MockMvcBuilders.standaloneSetup(new ExecutionApi(null, token))
                    .setControllerAdvice(new ApiErrors()).build();
            http.perform(post("/executions/42/retry-now")
                            .contentType("application/json").content("{\"expectedAttempt\":1}"))
                    .andExpect(status().isForbidden());
            http.perform(post("/executions/42/retry-now").header("X-Admin-Token", "invalid")
                            .contentType("application/json").content("{\"expectedAttempt\":\"1\"}"))
                    .andExpect(status().isForbidden());
            http.perform(post("/executions/42/retry-now").header("X-Admin-Token", "invalid")
                            .contentType("application/json").content("{\"expectedAttempt\":1}"))
                    .andExpect(status().isForbidden());
        }
    }
}
