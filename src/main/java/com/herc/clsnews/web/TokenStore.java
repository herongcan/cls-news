package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;

@Component
@ConditionalOnProperty(prefix = "app.security", name = "enabled", havingValue = "true")
public class TokenStore {

    private static final Logger log = LoggerFactory.getLogger(TokenStore.class);

    private static final int TOKEN_BYTES = 32;

    private static final long REFRESH_GRACE_MS = 30_000L;

    public record Tokens(String user, String role,
                         String accessToken, long accessExpiresAt,
                         String refreshToken, long refreshExpiresAt) {
        public long accessExpiresIn() {
            return Math.max(0, (accessExpiresAt - System.currentTimeMillis()) / 1000);
        }
    }

    public record Principal(String user, String role, long expiresAt) { }

    private record Row(String username, String role, String session, long expiresAt) { }

    private static final RowMapper<Row> MAP = (rs, i) -> new Row(
            rs.getString("username"), rs.getString("role"),
            rs.getString("session"), rs.getLong("expires_at"));

    private static final String SELECT_BY_HASH = """
            SELECT username, role, session, expires_at FROM auth_token
            WHERE token_hash = ? AND kind = ?
            """;

    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();
    private final Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
    private final Duration accessTtl;
    private final Duration refreshTtl;

    public TokenStore(JdbcTemplate jdbc, AppProps props) {
        this.jdbc = jdbc;
        this.accessTtl = props.getSecurity().getTokenAccessTtl();
        this.refreshTtl = props.getSecurity().getTokenRefreshTtl();
        log.info("令牌有效期：access {}，refresh {}（存 auth_token 表，重启不失效）", accessTtl, refreshTtl);
    }

    public Tokens issue(String user, String role) {
        purgeExpired();
        return issueInSession(user, role, newToken());
    }

    private Tokens issueInSession(String user, String role, String session) {
        long now = System.currentTimeMillis();
        String a = newToken();
        String r = newToken();
        long accessExp = now + accessTtl.toMillis();
        long refreshExp = now + refreshTtl.toMillis();

        jdbc.update("""
                INSERT INTO auth_token (token_hash, kind, username, role, session, expires_at, created_at)
                VALUES (?,?,?,?,?,?,?)
                """, hash(a), "access", user, role, session, accessExp, now);
        jdbc.update("""
                INSERT INTO auth_token (token_hash, kind, username, role, session, expires_at, created_at)
                VALUES (?,?,?,?,?,?,?)
                """, hash(r), "refresh", user, role, session, refreshExp, now);

        log.debug("签发令牌 user={} role={} access 到期={}", user, role, accessExp);
        return new Tokens(user, role, a, accessExp, r, refreshExp);
    }

    public Principal resolveAccess(String token) {
        if (token == null || token.isEmpty()) return null;
        String h = hash(token);
        List<Row> rows = jdbc.query(SELECT_BY_HASH, MAP, h, "access");
        if (rows.isEmpty()) return null;

        Row e = rows.get(0);
        if (e.expiresAt() <= System.currentTimeMillis()) {
            // 惰性删除：过期行留着不会误放行（上面已经判了时间），但会让表只增不减。
            // 只在「确实存在且已过期」时才写一次库，伪造的随机串不会触发任何写操作。
            jdbc.update("DELETE FROM auth_token WHERE token_hash = ?", h);
            return null;
        }
        return new Principal(e.username(), e.role(), e.expiresAt());
    }

    public Tokens refresh(String refreshToken) {
        if (refreshToken == null || refreshToken.isEmpty()) return null;
        String h = hash(refreshToken);
        long now = System.currentTimeMillis();

        List<Row> rows = jdbc.query(SELECT_BY_HASH, MAP, h, "refresh");
        if (rows.isEmpty()) {
            // 找不到 = 过期后被清掉了 / 这次登录已经登出 / 签发它的库不是这个库。
            // 排查「刷着刷着要重登」时，这条 WARN 说明服务端确实拒了一个真令牌，
            // 而不是前端压根没带上（后者日志里不会有任何记录）。
            log.warn("refresh 被拒：令牌不在库里（前 8 位 {}）", h.substring(0, 8));
            return null;
        }

        Row e = rows.get(0);
        if (e.expiresAt() <= now) {
            jdbc.update("DELETE FROM auth_token WHERE token_hash = ?", h);
            log.warn("refresh 被拒：令牌已过期 user={}", e.username());
            return null;
        }

        jdbc.update("UPDATE auth_token SET expires_at = MIN(expires_at, ?) WHERE token_hash = ?",
                now + REFRESH_GRACE_MS, h);

        log.debug("刷新令牌 user={}", e.username());
        // 沿用同一个 session：登出时才能把这一串换下来的 access 一起清掉
        Tokens t = issueInSession(e.username(), e.role(), e.session());
        purgeExpired();
        return t;
    }

    public int revoke(String refreshToken) {
        if (refreshToken == null || refreshToken.isEmpty()) return 0;
        List<Row> rows = jdbc.query(SELECT_BY_HASH, MAP, hash(refreshToken), "refresh");
        if (rows.isEmpty()) return 0;

        Row e = rows.get(0);
        int removed = jdbc.update("DELETE FROM auth_token WHERE session = ?", e.session());
        log.debug("登出 user={} 作废 {} 条", e.username(), removed);
        return removed;
    }

    private void purgeExpired() {
        int n = jdbc.update("DELETE FROM auth_token WHERE expires_at <= ?", System.currentTimeMillis());
        if (n > 0) log.debug("清理过期令牌 {} 条", n);
    }

    private String newToken() {
        byte[] buf = new byte[TOKEN_BYTES];
        random.nextBytes(buf);
        return encoder.encodeToString(buf);
    }

    private static String hash(String token) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须提供的算法，走到这里说明运行环境被裁剪过
            throw new IllegalStateException("缺少 SHA-256", e);
        }
    }
}
