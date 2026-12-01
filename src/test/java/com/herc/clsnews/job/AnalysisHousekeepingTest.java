package com.herc.clsnews.job;

import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 启动期维护：把上次进程留下的 {@code analyzing} 捡回来、清掉过期记账。
 *
 * <p>{@code resetStuck} 是「进程被杀时正在分析的那几条」的唯一出口 —— 少了它，那些行会一直
 * 停在 analyzing，既不会成功也不会被重试，页面上表现为永远转圈。以前它在
 * {@code AnalysisService} 的构造函数里，没有用例覆盖过。
 */
class AnalysisHousekeepingTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private NewsStore store;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
    }

    @Test
    @DisplayName("上次卡在 analyzing 的行，启动后回到 pending")
    void resetsStuckAnalyzing() throws Exception {
        long id = TestDb.insert(jdbc, "stuck", 100);
        store.claimOne(id).orElseThrow();
        assertThat(store.findById(id).orElseThrow().analysisStatus()).isEqualTo("analyzing");

        new AnalysisHousekeeping(store, TestClock.cst()).run();

        assertThat(store.findById(id).orElseThrow().analysisStatus())
                .as("不捡回来这条就永远转圈 —— 谁也救不了它")
                .isEqualTo("pending");
    }

    @Test
    @DisplayName("只清 7 天前的调用记录，近期的不动")
    void prunesOnlyOldCalls() throws Exception {
        long newsId = TestDb.insert(jdbc, "a", 100);
        Clock clock = TestClock.cst();
        long now = clock.millis() / 1000;
        long old = now - (AnalysisHousekeeping.CALL_RETENTION_DAYS + 3L) * 86400;
        jdbc.update("INSERT INTO analysis_call (ts, news_id, actor) VALUES (?,?,?)", old, newsId, "guest");
        jdbc.update("INSERT INTO analysis_call (ts, news_id, actor) VALUES (?,?,?)", now, newsId, "guest");

        new AnalysisHousekeeping(store, clock).run();

        assertThat(store.countCallsSince(0)).as("只留下今天这条").isEqualTo(1);
    }
}
