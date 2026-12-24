package com.herc.clsnews.web;

import com.herc.clsnews.ai.AnalysisResult;
import com.herc.clsnews.ai.Analyzer;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.job.IngestJob;
import com.herc.clsnews.model.News;
import com.herc.clsnews.source.NewsSource;
import com.herc.clsnews.source.Sources;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.store.SettingsStore;
import com.herc.clsnews.store.VisitStore;
import com.herc.clsnews.support.TestAnalysis;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 状态快照的口径：字段顺序稳定、游客看不到访客数、额度按角色给。
 *
 * <p>这些以前是控制器里的私有方法，只能靠 MockMvc 走 HTTP 才测得到；
 * 现在拼装是独立 Bean，可以直接断言 Map。
 */
class StatusReportTest {

    @TempDir
    Path dir;

    private AppProps props;
    private StatusReport report;
    private SettingsStore settings;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate jdbc = TestDb.create(dir);
        NewsStore store = new NewsStore(jdbc);
        props = new AppProps();
        props.setSource("mock");
        TestDb.insert(jdbc, "a", 100);

        IngestJob ingest = mock(IngestJob.class);
        when(ingest.getTotalRuns()).thenReturn(3L);
        NewsSource source = mock(NewsSource.class);
        when(source.id()).thenReturn("mock");
        when(source.label()).thenReturn("mock (假数据)");

        settings = new SettingsStore(jdbc, props);
        report = new StatusReport(store, new VisitStore(jdbc, TestClock.cst()), ingest,
                new Sources(List.of(source), props),
                TestAnalysis.service(store, new StubAnalyzer(), props, TestClock.cst()),
                props, TestClock.cst(), settings);
    }

    @Test
    @DisplayName("游客拿不到访客数：内部数字不该铺在公开页面上")
    void guestHasNoVisitNumbers() {
        Map<String, Object> guest = report.forRole(BasicAuthFilter.ROLE_GUEST);

        assertThat(guest).doesNotContainKeys("visitToday", "visitTotal");
        assertThat(report.forRole(BasicAuthFilter.ROLE_RO)).containsKeys("visitToday", "visitTotal");
    }

    @Test
    @DisplayName("额度按角色给：游客看自己的 10 次，不是全站 300")
    void capFollowsRole() {
        props.getSecurity().setGuestDailyCap(7);

        assertThat(report.forRole(BasicAuthFilter.ROLE_GUEST).get("analysisCap")).isEqualTo(7);
        assertThat(report.forRole(BasicAuthFilter.ROLE_RW).get("analysisCap"))
                .isEqualTo(props.getAnalysis().getDailyCap());
    }

    @Test
    @DisplayName("游客 AI 总开关随库下发：admin 关掉后下一次拼装立刻变 false")
    void guestAiFlagFollowsSetting() {
        assertThat(report.forRole(BasicAuthFilter.ROLE_GUEST).get("guestAiEnabled")).isEqualTo(true);

        settings.setGuestAiEnabled(false);

        assertThat(report.forRole(BasicAuthFilter.ROLE_GUEST).get("guestAiEnabled")).isEqualTo(false);
        assertThat(report.forRole(BasicAuthFilter.ROLE_RW).get("guestAiEnabled")).isEqualTo(false);
    }

    @Test
    @DisplayName("拼装顺序稳定：前端与测试都按这个顺序断言")
    void keyOrderIsStable() {
        assertThat(report.forRole(BasicAuthFilter.ROLE_RW).keySet())
                .startsWith("total", "pending", "visitToday", "visitTotal", "source")
                .endsWith("analysisFailed");
    }

    private static final class StubAnalyzer implements Analyzer {
        @Override
        public String id() {
            return "stub";
        }

        @Override
        public AnalysisResult analyze(News news) {
            throw new UnsupportedOperationException("状态快照不该调模型");
        }

        @Override
        public String modelName() {
            return "stub";
        }
    }
}
