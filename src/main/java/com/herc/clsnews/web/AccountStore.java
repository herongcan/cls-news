package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(prefix = "app.security", name = "enabled", havingValue = "true")
public class AccountStore {

    private static final Logger log = LoggerFactory.getLogger(AccountStore.class);

    public record Account(String user, String role, byte[] secret) { }

    private final Map<String, Account> accounts;

    public AccountStore(AppProps props) {
        AppProps.Security cfg = props.getSecurity();
        String user = cfg.getUsername() == null ? "" : cfg.getUsername().trim();
        String pass = cfg.getPassword() == null ? "" : cfg.getPassword();

        if (user.isBlank() || pass.isBlank()) {
            throw new IllegalStateException("""
                    已开启 app.security.enabled=true，但用户名或密码为空。
                    请设置环境变量 APP_USER / APP_PASSWORD（或 app.security.username/password）。
                    这里故意让启动失败：空密码的「已开启鉴权」比明说没开更危险。""");
        }

        Map<String, Account> map = new LinkedHashMap<>();
        map.put(user, account(user, pass, BasicAuthFilter.ROLE_RW));
        addList(map, cfg.getGuest(), BasicAuthFilter.ROLE_GUEST, "游客");
        addList(map, cfg.getReadOnly(), BasicAuthFilter.ROLE_RO, "只读");

        this.accounts = Map.copyOf(map);
        // 打印用户名而不是数量：账号配错（重名、漏写变量）时一眼就能看出来
        log.info("已开启访问控制：可写 {}，游客 {}，只读 {}",
                user,
                namesOf(map, BasicAuthFilter.ROLE_GUEST),
                namesOf(map, BasicAuthFilter.ROLE_RO));

        // 默认口令是已知的（写在 application.yml 与登录页上），上线不换等于把门开着。
        // 只告警不拒绝启动：这是十来个同事共用的内网工具，硬拦会让人为了「先跑起来」
        // 去改代码跳过检查，反而更糟。但要留一条显眼的日志，做安全排查时能对得上时间。
        if ("admin".equals(pass)) {
            log.warn("主账号 {} 仍在使用默认密码 admin —— 放到公网前务必用 APP_PASSWORD 覆盖", user);
        }
    }

    private static Account account(String user, String pass, String role) {
        return new Account(user, role, (user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    private static List<String> namesOf(Map<String, Account> map, String role) {
        return map.entrySet().stream()
                .filter(e -> role.equals(e.getValue().role()))
                .map(Map.Entry::getKey)
                .toList();
    }

    private void addList(Map<String, Account> map, String raw, String role, String label) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        for (String entry : raw.split(",")) {
            String e = entry.trim();
            if (e.isEmpty()) continue;
            int idx = e.indexOf(':');
            if (idx <= 0 || idx == e.length() - 1) {
                log.warn("忽略格式错误的{}账号（应为 user:pass）: {}", label, e);
                continue;
            }
            String u = e.substring(0, idx).trim();
            String p = e.substring(idx + 1);
            if (map.containsKey(u)) {
                // 同名不覆盖：先到先得，避免手误把已有账号降级
                log.warn("{}账号 {} 与已有账号重名，已忽略", label, u);
                continue;
            }
            map.put(u, account(u, p, role));
        }
    }

    public Account verifyBasic(byte[] raw) {
        int colon = -1;
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] == ':') { colon = i; break; }
        }
        if (colon <= 0) return null;
        String user = new String(raw, 0, colon, StandardCharsets.UTF_8);
        Account acct = accounts.get(user);
        if (acct == null) return null;
        return MessageDigest.isEqual(raw, acct.secret()) ? acct : null;
    }

    public Account find(String user) {
        return user == null ? null : accounts.get(user);
    }
}
