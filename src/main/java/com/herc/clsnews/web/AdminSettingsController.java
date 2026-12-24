package com.herc.clsnews.web;

import com.herc.clsnews.error.ApiException;
import com.herc.clsnews.store.SettingsStore;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/settings")
@Slf4j
public class AdminSettingsController {

    public record SettingsRequest(Boolean guestAiEnabled) { }

    private final SettingsStore settings;

    public AdminSettingsController(SettingsStore settings) {
        this.settings = settings;
    }

    @GetMapping
    public Map<String, Object> get(HttpServletRequest req) {
        requireAdmin(req);
        return view();
    }

    @PutMapping
    public Map<String, Object> update(@RequestBody SettingsRequest body, HttpServletRequest req) {
        requireAdmin(req);
        if (body == null || body.guestAiEnabled() == null) {
            throw new ApiException(400, "BAD_REQUEST", "guestAiEnabled 必须是 true 或 false");
        }
        settings.setGuestAiEnabled(body.guestAiEnabled());
        log.info("游客 AI 总开关改为 {}（by {}）", body.guestAiEnabled(), req.getAttribute(BasicAuthFilter.USER_ATTR));
        return view();
    }

    private Map<String, Object> view() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("guestAiEnabled", settings.guestAiEnabled());
        return body;
    }

    // Filter 已经拦了非 rw，这里再判一次：别让权限只活在一层里
    private static void requireAdmin(HttpServletRequest req) {
        if (!BasicAuthFilter.ROLE_RW.equals(Roles.of(req))) {
            throw new ApiException(403, "FORBIDDEN", "只有主账号可以修改设置");
        }
    }
}
