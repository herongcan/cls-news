package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@ConditionalOnProperty(prefix = "app.security", name = "enabled", havingValue = "true")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    public record RefreshRequest(String refreshToken) { }

    private final AccountStore accounts;
    private final TokenStore tokens;
    private final LoginThrottle throttle;
    private final AppProps props;

    public AuthController(AccountStore accounts, TokenStore tokens, LoginThrottle throttle, AppProps props) {
        this.accounts = accounts;
        this.tokens = tokens;
        this.throttle = throttle;
        this.props = props;
    }

    @PostMapping("/token")
    public ResponseEntity<Map<String, Object>> token(
            @RequestHeader(value = "Authorization", required = false) String header,
            HttpServletRequest req) {

        String ip = ClientIp.of(req, props.getSecurity().isTrustForwardedHeaders());
        String user = basicUser(header);

        LoginThrottle.Decision d = throttle.check(ip, user);
        if (!d.allowed()) {
            // 日志留一条：连续 429 出现在运维视角里就是「有人在试口令」
            log.warn("换令牌被限流：ip={} user={} 还需等待 {}s", ip, user, d.retryAfterSec());
            return ResponseEntity.status(429)
                    .header("Retry-After", String.valueOf(d.retryAfterSec()))
                    .body(Map.of("error", "登录尝试过于频繁，请 " + humanWait(d.retryAfterSec()) + "后再试"));
        }

        AccountStore.Account acct = verify(header);
        if (acct == null) {
            long delay = throttle.recordFailure(ip, user);
            pause(delay);
            return ResponseEntity.status(HttpServletResponse.SC_UNAUTHORIZED)
                    .body(Map.of("error", "账号或密码不对"));
        }

        throttle.recordSuccess(ip, user);
        return ResponseEntity.ok(body(tokens.issue(acct.user(), acct.role())));
    }

    private static String humanWait(long sec) {
        if (sec < 60) return sec + " 秒";
        long min = (sec + 59) / 60;
        if (min < 60) return min + " 分钟";
        return (min + 59) / 60 + " 小时";
    }

    private static void pause(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            // 被中断（容器关闭）就不要再拖，把标志位还回去
            Thread.currentThread().interrupt();
        }
    }

    private AccountStore.Account verify(String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(header.substring(6).trim());
            return accounts.verifyBasic(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String basicUser(String header) {
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return "";
        }
        try {
            byte[] raw = Base64.getDecoder().decode(header.substring(6).trim());
            int colon = -1;
            for (int i = 0; i < raw.length; i++) {
                if (raw[i] == ':') { colon = i; break; }
            }
            if (colon <= 0) return "";
            return new String(raw, 0, colon, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    @PostMapping("/refresh")
    public ResponseEntity<Map<String, Object>> refresh(@RequestBody(required = false) RefreshRequest req) {
        TokenStore.Tokens t = tokens.refresh(req == null ? null : req.refreshToken());
        if (t == null) {
            return ResponseEntity.status(HttpServletResponse.SC_UNAUTHORIZED)
                    .body(Map.of("error", "登录已过期，请重新登录"));
        }
        return ResponseEntity.ok(body(t));
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(@RequestBody(required = false) RefreshRequest req) {
        tokens.revoke(req == null ? null : req.refreshToken());
        return Map.of("ok", true);
    }

    private Map<String, Object> body(TokenStore.Tokens t) {
        // 用 LinkedHashMap 而不是 Map.of：字段顺序固定，curl 输出读起来不用来回扫
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("user", t.user());
        m.put("role", t.role());
        m.put("accessToken", t.accessToken());
        m.put("accessExpiresAt", t.accessExpiresAt());
        m.put("expiresIn", t.accessExpiresIn());
        m.put("refreshToken", t.refreshToken());
        m.put("refreshExpiresAt", t.refreshExpiresAt());
        return m;
    }
}
