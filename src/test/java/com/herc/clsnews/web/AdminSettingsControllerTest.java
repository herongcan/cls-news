package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.SettingsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminSettingsControllerTest {

    @TempDir
    Path dir;

    private SettingsStore settings;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate jdbc = TestDb.create(dir);
        settings = new SettingsStore(jdbc, new AppProps());
        mvc = MockMvcBuilders
                .standaloneSetup(new AdminSettingsController(settings))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder as(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder b, String role) {
        return b.requestAttr(BasicAuthFilter.ROLE_ATTR, role)
                .requestAttr(BasicAuthFilter.USER_ATTR, "someone");
    }

    @Test
    @DisplayName("默认开启；PUT 关掉后 GET 与 SettingsStore 都读到 false")
    void getAndUpdate() throws Exception {
        mvc.perform(as(get("/api/admin/settings"), "rw"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.guestAiEnabled").value(true));

        mvc.perform(as(put("/api/admin/settings"), "rw")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guestAiEnabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.guestAiEnabled").value(false));

        assertThat(settings.guestAiEnabled()).isFalse();
        mvc.perform(as(get("/api/admin/settings"), "rw"))
                .andExpect(jsonPath("$.guestAiEnabled").value(false));

        mvc.perform(as(put("/api/admin/settings"), "rw")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guestAiEnabled\":true}"))
                .andExpect(jsonPath("$.guestAiEnabled").value(true));
        assertThat(settings.guestAiEnabled()).isTrue();
    }

    @Test
    @DisplayName("字段缺失或类型不对返回 400，不会把开关悄悄改掉")
    void badBodyIs400() throws Exception {
        mvc.perform(as(put("/api/admin/settings"), "rw")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));

        mvc.perform(as(put("/api/admin/settings"), "rw")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guestAiEnabled\":\"maybe\"}"))
                .andExpect(status().isBadRequest());

        assertThat(settings.guestAiEnabled()).isTrue();
    }

    @Test
    @DisplayName("控制器自己也挡非 rw：不依赖过滤器也已是一道门")
    void nonRwIs403() throws Exception {
        mvc.perform(as(get("/api/admin/settings"), "guest"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(as(put("/api/admin/settings"), "ro")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"guestAiEnabled\":false}"))
                .andExpect(status().isForbidden());
        assertThat(settings.guestAiEnabled()).isTrue();
    }
}
