package com.herc.clsnews.store;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class SettingsStoreTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private AppProps props;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        props = new AppProps();
    }

    @Test
    @DisplayName("库里没有记录时回落到配置默认值，改了配置就跟着变")
    void fallsBackToConfig() {
        assertThat(new SettingsStore(jdbc, props).guestAiEnabled()).isTrue();

        props.getSecurity().setGuestAiEnabled(false);
        assertThat(new SettingsStore(jdbc, props).guestAiEnabled()).isFalse();
    }

    @Test
    @DisplayName("写库后立即读回新值，重建实例（模拟重启）依然生效并压过配置")
    void persistedOverridesConfig() {
        SettingsStore s = new SettingsStore(jdbc, props);

        s.setGuestAiEnabled(false);
        assertThat(s.guestAiEnabled()).isFalse();
        assertThat(new SettingsStore(jdbc, props).guestAiEnabled()).isFalse();

        s.setGuestAiEnabled(true);
        assertThat(new SettingsStore(jdbc, props).guestAiEnabled()).isTrue();
    }
}
