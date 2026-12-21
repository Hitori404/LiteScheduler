package com.xq.litescheduler;

import com.xq.litescheduler.api.ApiErrors;
import com.xq.litescheduler.api.ExecutionApi;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RetryAccessTests {
    @Test
    void retryRequiresConfiguredTokenBeforeAccessingExecution() throws Exception {
        for (String token : new String[]{"", "configured"}) {
            var http = MockMvcBuilders.standaloneSetup(new ExecutionApi(null, token))
                    .setControllerAdvice(new ApiErrors()).build();
            http.perform(post("/executions/42/retry-now")
                            .contentType("application/json").content("{\"expectedAttempt\":1}"))
                    .andExpect(status().isForbidden());
            http.perform(post("/executions/42/retry-now").header("X-Admin-Token", "invalid")
                            .contentType("application/json").content("{\"expectedAttempt\":1}"))
                    .andExpect(status().isForbidden());
        }
    }
}
