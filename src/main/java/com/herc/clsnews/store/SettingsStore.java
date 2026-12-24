package com.herc.clsnews.store;

import com.herc.clsnews.config.AppProps;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public class SettingsStore {

    private static final String KEY_GUEST_AI = "guest.ai.enabled";

    private final JdbcTemplate jdbc;
    private final AppProps props;

    public SettingsStore(JdbcTemplate jdbc, AppProps props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    // 每次查库而不是进程内缓存：admin 改完下一个请求就生效，也不怕重启后内存和库不一致
    public boolean guestAiEnabled() {
        List<String> rows = jdbc.queryForList(
                "SELECT value FROM setting WHERE key = ?", String.class, KEY_GUEST_AI);
        if (rows.isEmpty()) {
            return props.getSecurity().isGuestAiEnabled();
        }
        return "true".equalsIgnoreCase(rows.get(0).trim());
    }

    public void setGuestAiEnabled(boolean enabled) {
        jdbc.update("""
                INSERT INTO setting (key, value) VALUES (?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value
                """, KEY_GUEST_AI, Boolean.toString(enabled));
    }
}
