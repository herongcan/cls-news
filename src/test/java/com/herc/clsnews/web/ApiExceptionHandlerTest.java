package com.herc.clsnews.web;

import com.herc.clsnews.error.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 统一出口的契约测试。
 *
 * <p>这里断言的是「响应体形状」，不是某个控制器：前端按 {@code code} 分支决定是等一下再试
 * 还是去改配置，形状变了整条交互就错了。
 */
class ApiExceptionHandlerTest {

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Boom())
            .setControllerAdvice(new ApiExceptionHandler())
            .build();

    @Test
    @DisplayName("ApiException：状态码照抄，body 是 {error, code}")
    void mapsApiException() throws Exception {
        mvc.perform(get("/boom/api"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error").value("今日额度已用完"))
                .andExpect(jsonPath("$.code").value("CAPPED"));
    }

    @Test
    @DisplayName("ResponseStatusException：保留 rag 那套 {error, message}，不跟着改形状")
    void keepsSpringShape() throws Exception {
        mvc.perform(get("/boom/spring"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("语义检索未开启"))
                .andExpect(jsonPath("$.error").value("503 SERVICE_UNAVAILABLE"));
    }

    @RestController
    static class Boom {

        @GetMapping("/boom/api")
        String api() {
            throw new ApiException(429, "CAPPED", "今日额度已用完");
        }

        @GetMapping("/boom/spring")
        String spring() {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "语义检索未开启");
        }
    }
}
