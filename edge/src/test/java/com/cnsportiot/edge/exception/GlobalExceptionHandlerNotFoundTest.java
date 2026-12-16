package com.cnsportiot.edge.exception;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 不存在的接口返回 404 与路径,不再落到兜底处理返回 500 */
class GlobalExceptionHandlerNotFoundTest {

    @RestController
    static class Ping {
        @GetMapping("/local/ping")
        String ping() {
            return "ok";
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Ping())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @Test
    void unknownPath_returns404WithPath() throws Exception {
        mvc.perform(get("/local/outbox"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400))
                .andExpect(jsonPath("$.message").value("接口不存在: /local/outbox"));
    }

    @Test
    void wrongMethod_returns404() throws Exception {
        mvc.perform(post("/local/ping"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(40400));
    }
}
