package com.bitadilat.common;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.bitadilat.ApiTestBase;
import org.junit.jupiter.api.Test;

class HealthControllerTest extends ApiTestBase {

    @Test
    void healthEndpointsReturnUpAndDbLatencyWithoutAuth() throws Exception {
        for (String path : new String[] {"/api/v1/health", "/health"}) {
            mvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UP"))
                    .andExpect(jsonPath("$.service").value("bitadilat-api"))
                    .andExpect(jsonPath("$.database").value("UP"))
                    .andExpect(jsonPath("$.dbLatencyMs").isNumber())
                    .andExpect(jsonPath("$.uptimeSeconds").isNumber())
                    .andExpect(jsonPath("$.timestamp").isNotEmpty());
        }
    }

    @Test
    void healthEndpointIgnoresInvalidBearerToken() throws Exception {
        mvc.perform(get("/api/v1/health").header("Authorization", "Bearer bozuk.eski.token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }
}
