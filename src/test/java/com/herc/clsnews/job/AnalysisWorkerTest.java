package com.herc.clsnews.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.ai.AnalysisQuota;
import com.herc.clsnews.ai.AnalysisResult;
import com.herc.clsnews.ai.AnalysisRunner;
import com.herc.clsnews.ai.Analyzer;
import com.herc.clsnews.ai.Analyzers;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestAnalyzers;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 后台链路的策略：一次拿几条、连续失败什么时候收手、收手时把没轮到的放回去。
 *
 * <p>最要紧的是最后一条：{@code claimPending} 已经把整批置成 analyzing，中途放弃却不回退的话，
 * 剩下的几条会一直挂着，直到下次重启才被捡回来 —— 期间页面上是「一直转圈」，
 * 日志里一个字都没有。
 */
class AnalysisWorkerTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private NewsStore store;
    private AppProps props;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
        props = new AppProps();
        props.getAnalysis().setDailyCap(300);
        for (int i = 1; i <= 5; i++) {
            TestDb.insert(jdbc, "n" + i, 100 + i);
        }
    }

    private AnalysisWorker worker(Analyzer analyzer) {
        Analyzers analyzers = TestAnalyzers.single(analyzer);
        return new AnalysisWorker(store, analyzers,
                new AnalysisQuota(store, props, TestClock.cst()),
                new AnalysisRunner(store, analyzers, new ObjectMapper()));
    }

    @Test
    @DisplayName("正常：一轮最多 3 条，状态转 done，按 auto 记账")
    void processesABatch() {
        worker(new OkAnalyzer()).tick();

        assertThat(store.countByStatus("done")).isEqualTo(3);
        assertThat(store.countByStatus("pending")).as("剩下的留给下一轮").isEqualTo(2);
        assertThat(store.countByStatus("analyzing")).isZero();
        assertThat(store.countCallsSince(0, AnalysisRunner.AUTO_ACTOR)).isEqualTo(3);
        assertThat(store.countCallsSince(0, "guest")).as("后台分析不占游客额度").isZero();
    }

    @Test
    @DisplayName("连续失败两条：本轮中止，没轮到的打回 pending")
    void abortsAndReleasesClaims() {
        worker(new BrokenAnalyzer()).tick();

        assertThat(store.countByStatus("failed")).isEqualTo(2);
        assertThat(store.countByStatus("analyzing"))
                .as("不能留下没人管的 analyzing —— 那是「永远转圈」的来源")
                .isZero();
        assertThat(store.countByStatus("pending")).isEqualTo(3);
    }

    @Test
    @DisplayName("额度打满：一条都不认领，全部留在 pending 等明天")
    void doesNothingWhenCapped() {
        props.getAnalysis().setDailyCap(0);

        worker(new OkAnalyzer()).tick();

        assertThat(store.countByStatus("pending")).isEqualTo(5);
        assertThat(store.countByStatus("analyzing")).isZero();
        assertThat(store.countCallsSince(0, AnalysisRunner.AUTO_ACTOR)).isZero();
    }

    @Test
    @DisplayName("实现没就绪：不认领，别把 pending 一条条刷成 failed")
    void doesNothingWhenNotReady() {
        worker(new NotReadyAnalyzer()).tick();

        assertThat(store.countByStatus("pending")).isEqualTo(5);
        assertThat(store.countByStatus("failed"))
                .as("补好 key 之后这些还会自动继续，不该提前判死")
                .isZero();
    }

    private static final class OkAnalyzer implements Analyzer {
        @Override
        public String id() {
            return "ok";
        }

        @Override
        public String modelName() {
            return "test-model";
        }

        @Override
        public AnalysisResult analyze(News news) {
            return new AnalysisResult("neutral", 0.5, "摘要", "", List.of(), List.of(), "test-model");
        }
    }

    private static final class BrokenAnalyzer implements Analyzer {
        @Override
        public String id() {
            return "broken";
        }

        @Override
        public String modelName() {
            return "test-model";
        }

        @Override
        public AnalysisResult analyze(News news) {
            throw new IllegalStateException("上游 502");
        }
    }

    private static final class NotReadyAnalyzer implements Analyzer {
        @Override
        public String id() {
            return "not-ready";
        }

        @Override
        public String modelName() {
            return "test-model";
        }

        @Override
        public boolean ready() {
            return false;
        }

        @Override
        public AnalysisResult analyze(News news) {
            throw new AssertionError("没就绪时不该被调用");
        }
    }
}
