package com.herc.clsnews.web;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code GET /api/status}：一行「服务现在什么状态」。
 *
 * <p>拼装在 {@link StatusReport}，这里只补一个 {@code role} 字段 ——
 * 页面需要知道「你现在是什么身份」才能解释为什么有些数字没给（游客看不到访客数）。
 * 这个字段刻意由控制器加而不是拼装里带：它是「谁在问」，不是「服务状态」的一部分。
 */
@RestController
@RequestMapping("/api")
public class StatusController {

    private final StatusReport report;

    public StatusController(StatusReport report) {
        this.report = report;
    }

    @GetMapping("/status")
    public Map<String, Object> status(HttpServletRequest req) {
        String role = Roles.of(req);
        Map<String, Object> body = new LinkedHashMap<>(report.forRole(role));
        body.put("role", role);
        return body;
    }
}
