package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.SettingsStore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

@Component
@ConditionalOnProperty(prefix = "app.security", name = "enabled", havingValue = "true")
@Slf4j
public class BasicAuthFilter extends OncePerRequestFilter {

    public static final String ROLE_ATTR = "cls.role";
    public static final String USER_ATTR = "cls.user";

    public static final String ROLE_RW = "rw";
    public static final String ROLE_GUEST = "guest";
    public static final String ROLE_RO = "ro";

    private static final Set<String> PAGE_PATHS = Set.of("/", "/index.html", "/legacy.html");

    private static final Set<String> AUTH_ENDPOINTS = Set.of("/api/auth/token", "/api/auth/refresh", "/api/auth/logout");

    private static final Set<String> READ_ONLY_DENY = Set.of("/api/visits/logs");

    // 语义检索对全部角色开放（2026-11-30 起）：每次查询要调一次 embedding，
    // 真正的闸门是 SearchThrottle（按账号、无账号按 IP），不是角色。
    // 仍然只给 rw 的只有运维端点：回填会批量烧额度，state 是排查用的
    private static final Set<String> RAG_OPS = Set.of("/api/rag/index", "/api/rag/state");

    private static final Set<String> GUEST_DENY =
            Set.of("/api/visits", "/api/visits/logs");

    private static final Set<String> READ_ONLY_POST = Set.of("/api/visit/ping");

    private static final Pattern ANALYZE_PATH = Pattern.compile("^/api/news/\\d+/analyze(?:/stream)?$");

    private static final Set<String> GUEST_POST = Set.of(
            "/api/visit/ping", "/api/agent/research", "/api/agent/research/stream");

    private static final String ADMIN_PREFIX = "/api/admin/";

    private static final String AGENT_PREFIX = "/api/agent/";

    private static final List<String> ASSET_PREFIXES = List.of("/assets/", "/static/");

    private static final Set<String> BROWSER_PROBES = Set.of(
            "/favicon.ico", "/robots.txt",
            "/apple-touch-icon.png", "/apple-touch-icon-precomposed.png");

    private final TokenStore tokens;
    private final Set<String> permitPaths;
    private final SettingsStore settings;

    public BasicAuthFilter(AppProps props, TokenStore tokens, SettingsStore settings) {
        this.tokens = tokens;
        this.settings = settings;
        this.permitPaths = Set.of(props.getSecurity().getPermitPaths() == null
                ? new String[]{"/healthz"} : props.getSecurity().getPermitPaths());
        log.info("放行路径 {}，换发凭证端点 {}", permitPaths, AUTH_ENDPOINTS);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {

        String uri = req.getRequestURI();

        // 白名单必须用「完全相等」而不是 startsWith。实测过：写成 startsWith 时，
        // /healthz/../api/status 会因为前缀是 /healthz 而被放行，然后交给下游做路径规范化——
        // 能不能挡住完全取决于 Tomcat 的实现，等于把安全交给别人的默认值。
        // 另外显式拒绝带 .. 或 // 的请求：规范化时机在不同容器/版本上不一致，不赌。
        if ((permitPaths.contains(uri) || PAGE_PATHS.contains(uri)
                || BROWSER_PROBES.contains(uri)
                || isPublicAsset(uri) || isAuthEndpoint(req, uri))
                && !looksLikeTraversal(uri)) {
            chain.doFilter(req, resp);
            return;
        }

        String header = req.getHeader("Authorization");

        // Bearer 是唯一被接受的凭证。Basic 换票走的是上面那条白名单，
        // 压根到不了这里 —— 所以下面那个 Basic 分支只负责说「不行」。
        if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            TokenStore.Principal p = tokens.resolveAccess(header.substring(7).trim());
            if (p != null) {
                if (!allowed(req, uri, p.role())) {
                    deny(resp, p.role(), guestAiBlocked(uri));
                    return;
                }
                req.setAttribute(ROLE_ATTR, p.role());
                req.setAttribute(USER_ATTR, p.user());
                chain.doFilter(req, resp);
                return;
            }
            // token 无效直接 401，不落到下面的 Basic 分支：
            // 带着过期 token 的请求再回头试 Basic 没有意义，前端拿到 401 会自己刷新。
            //
            // 这条 WARN 是排查「莫名其妙要重新登录」的唯一线索：它证明请求**确实带了**
            // 令牌，是服务端不认（被登出、换过库、或签发它的那次进程已经不在了）。
            // 反过来，如果日志里没有这条、页面却在弹重登，那就是前端根本没把令牌发出来
            // （本地存储被清）—— 两种情况的修法完全不同，别混。
            log.warn("Bearer 令牌不被认可：uri={} ua={}", uri, agentOf(req));
            unauthorized(resp);
            return;
        }

        if (header != null && header.regionMatches(true, 0, "Basic ", 0, 6)) {
            // Basic 只对 POST /api/auth/token 有意义，而那条路径在上面已经被放行了，
            // 走不到这里。所以此刻出现的 Basic 一定是「拿密码直连业务接口」——
            // 收掉它不是洁癖：密码是长期凭证，一旦能直连，令牌的所有作废手段
            //（登出、旋转、过期）都能被绕过，等于令牌体系白做。
            //
            // 文案写成「该怎么做」而不是「认证失败」：老脚本沿用 curl -u 时会拿到这句，
            // 照着改一步就能跑，不用去翻文档猜哪里错了。
            log.warn("拒绝 Basic 直连业务接口：uri={} ua={}", uri, agentOf(req));
            basicRejected(resp);
            return;
        }

        unauthorized(resp);
    }

    private static boolean isAuthEndpoint(HttpServletRequest req, String uri) {
        return AUTH_ENDPOINTS.contains(uri) && "POST".equals(req.getMethod());
    }

    private void unauthorized(HttpServletResponse resp) throws IOException {
        resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("需要登录");
    }

    private void basicRejected(HttpServletResponse resp) throws IOException {
        resp.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        resp.setContentType("text/plain;charset=UTF-8");
        resp.getWriter().write("Basic 凭证只能用于 POST /api/auth/token，请先换取令牌再用 Bearer 访问");
    }

    private static String agentOf(HttpServletRequest req) {
        String ua = req.getHeader("User-Agent");
        if (ua == null) return "-";
        return ua.length() <= 60 ? ua : ua.substring(0, 60);
    }

    private boolean allowed(HttpServletRequest req, String uri, String role) {
        if (ROLE_RW.equals(role)) {
            return true;
        }
        if (ROLE_GUEST.equals(role)) {
            return allowedForGuest(req, uri);
        }
        return allowedForReadOnly(req, uri);
    }

    // 游客 AI 总闸（admin 接口可关）：分析 + 自由问答的所有路径，含 GET 的历史会话与供应商信息
    private boolean guestAiBlocked(String uri) {
        if (settings.guestAiEnabled()) {
            return false;
        }
        return (uri.equals("/api/agent") || uri.startsWith(AGENT_PREFIX))
                || ANALYZE_PATH.matcher(uri).matches();
    }

    private boolean allowedForGuest(HttpServletRequest req, String uri) {
        if (RAG_OPS.contains(uri) || GUEST_DENY.contains(uri) || uri.startsWith(ADMIN_PREFIX)) return false;
        if (guestAiBlocked(uri)) return false;
        String m = req.getMethod();
        if ("GET".equals(m) || "HEAD".equals(m) || "OPTIONS".equals(m)) return true;
        if (!"POST".equals(m)) return false;
        if (GUEST_POST.contains(uri)) return true;
        if (ANALYZE_PATH.matcher(uri).matches()) {
            return !"true".equalsIgnoreCase(req.getParameter("force"));
        }
        return false;
    }

    private boolean allowedForReadOnly(HttpServletRequest req, String uri) {
        if (RAG_OPS.contains(uri) || READ_ONLY_DENY.contains(uri) || uri.startsWith(ADMIN_PREFIX)) return false;
        String m = req.getMethod();
        if ("GET".equals(m) || "HEAD".equals(m) || "OPTIONS".equals(m)) return true;
        return "POST".equals(m) && READ_ONLY_POST.contains(uri);
    }

    private void deny(HttpServletResponse resp, String role, boolean guestAiOff) throws IOException {
        resp.setStatus(HttpServletResponse.SC_FORBIDDEN);
        resp.setContentType("text/plain;charset=UTF-8");
        String msg;
        if (ROLE_GUEST.equals(role)) {
            msg = guestAiOff
                    ? "游客账号暂未开放分析与问答，仅可浏览新闻"
                    : "游客账号只能看新闻、点「分析」和提问，访客数据与运维操作不可用";
        } else {
            msg = "该账号为只读账号，不能执行这个操作";
        }
        resp.getWriter().write(msg);
    }

    private boolean looksLikeTraversal(String uri) {
        return uri.contains("..") || uri.contains("//") || uri.contains(";");
    }

    private boolean isPublicAsset(String uri) {
        if (looksLikeTraversal(uri)) {
            return false;
        }
        boolean underPrefix = false;
        for (String prefix : ASSET_PREFIXES) {
            if (uri.startsWith(prefix)) {
                underPrefix = true;
                break;
            }
        }
        if (!underPrefix) {
            return false;
        }
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-' || c == '/';
            if (!safe) {
                return false;
            }
        }
        return true;
    }
}
