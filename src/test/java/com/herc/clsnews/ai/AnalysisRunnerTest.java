package com.herc.clsnews.ai;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestAnalyzers;
import com.herc.clsnews.support.TestDb;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 两条链路共用的那一段：记账 → 调模型 → 落库 / 标失败。
 *
 * <p>以前这段在手动与后台两条链路里各写一遍，所以这两条断言也各自只对其中一条成立 ——
 * 谁改漏一处，另一条链路就悄悄不记账或不标状态。
 */
class AnalysisRunnerTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private NewsStore store;
    private long newsId;
    private AppProps props;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
        newsId = TestDb.insert(jdbc, "a", 100);
        props = new AppProps();
        props.getAnalysis().setProvider("ok");
    }

    private AnalysisRunner runner(Analyzer analyzer) {
        return new AnalysisRunner(store, TestAnalyzers.single(analyzer), new ObjectMapper());
    }

    @Test
    @DisplayName("成功：结论与模型名落库、状态转 done、按 actor 记账")
    void successSavesAnalysisAndRecordsCall() throws Exception {
        News claimed = store.claimOne(newsId).orElseThrow();

        runner(new OkAnalyzer()).run(claimed, "guest");

        News after = store.findById(newsId).orElseThrow();
        assertThat(after.analysisStatus()).isEqualTo("done");
        assertThat(after.analysisJson()).contains("\"sentiment\":\"bullish\"");
        assertThat(after.model()).isEqualTo("test-model");
        assertThat(store.countCallsSince(0, "guest")).as("按传入的 actor 记一笔").isEqualTo(1);
        assertThat(store.countCallsSince(0, AnalysisRunner.AUTO_ACTOR)).isZero();
    }

    @Test
    @DisplayName("失败：原异常向上抛、状态转 failed，但账已经记了")
    void failureMarksFailedButStillRecordsCall() {
        News claimed = store.claimOne(newsId).orElseThrow();

        assertThatThrownBy(() -> runner(new BrokenAnalyzer()).run(claimed, AnalysisRunner.AUTO_ACTOR))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("上游 502");

        assertThat(store.findById(newsId).orElseThrow().analysisStatus()).isEqualTo("failed");
        // 先记账再调用：失败时 token 往往也花出去了，事后记会让「一直失败一直重试」不计数
        assertThat(store.countCallsSince(0, AnalysisRunner.AUTO_ACTOR)).isEqualTo(1);
    }

    @Test
    @DisplayName("流式执行：增量透传给回调，落库与记账和非流式一致")
    void streamingRunPassesDeltasAndSaves() throws Exception {
        News claimed = store.claimOne(newsId).orElseThrow();
        java.util.List<String> deltas = new java.util.ArrayList<>();

        runner(new StreamOkAnalyzer()).run(claimed, "guest", deltas::add);

        assertThat(deltas).containsExactly("{\"sentiment\":", "bullish}");
        News after = store.findById(newsId).orElseThrow();
        assertThat(after.analysisStatus()).isEqualTo("done");
        assertThat(after.analysisJson()).contains("\"sentiment\":\"bullish\"");
        assertThat(store.countCallsSince(0, "guest")).isEqualTo(1);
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
            return new AnalysisResult("bullish", 0.8, "摘要", "推论",
                    List.of("算力"), List.of(), "test-model");
        }
    }

    private static final class StreamOkAnalyzer implements Analyzer {
        @Override
        public String id() {
            return "stream-ok";
        }

        @Override
        public String modelName() {
            return "test-model";
        }

        @Override
        public AnalysisResult analyze(News news) {
            throw new UnsupportedOperationException("带回调的执行不该回落到非流式");
        }

        @Override
        public AnalysisResult analyze(News news, java.util.function.Consumer<String> onDelta) {
            onDelta.accept("{\"sentiment\":");
            onDelta.accept("bullish}");
            return new AnalysisResult("bullish", 0.8, "摘要", "", List.of(), List.of(), "test-model");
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
}
