package com.herc.clsnews.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.ai.AnalysisResult;
import com.herc.clsnews.ai.AnalysisService;
import com.herc.clsnews.ai.Analyzer;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import com.herc.clsnews.read.NewsViewFactory;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestAnalysis;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 流式分析接口：开流前拒绝走普通 JSON、开流后按 SSE 事件交付增量与结论。
 */
class AnalysisStreamApiTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private NewsStore store;
    private AppProps props;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
        props = new AppProps();
        props.getAnalysis().setEnabled(true);
        props.getAnalysis().setTimeoutMs(5000);
    }

    private MockMvc mvc(Analyzer analyzer) {
        AnalysisService analysis = TestAnalysis.service(store, analyzer, props, TestClock.cst());
        return MockMvcBuilders.standaloneSetup(
                        new AnalysisController(store, analysis, new NewsViewFactory(mapper, props),
                                props, new AgentStreams()))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("开流前：id 不存在就是普通 404 JSON，不是一条 error 事件")
    void notFoundBeforeStreaming() throws Exception {
        mvc(new StreamingAnalyzer(false)).perform(post("/api/news/99999/analyze/stream"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("开流前：栏目导流 400，提示与同步接口同一句")
    void promoRejectedBeforeStreaming() throws Exception {
        long id = TestDb.insert(jdbc, "promo", "【风口研报】算力需求超预期", "正文", 100);
        MvcResult r = mvc(new StreamingAnalyzer(false))
                .perform(post("/api/news/" + id + "/analyze/stream"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("PROMO_ITEM").contains("栏目导流");
    }

    @Test
    @DisplayName("流式：open → 多段 delta → done，done 里是落库后的完整条目")
    void streamDeliversDeltasThenDone() throws Exception {
        long id = TestDb.insert(jdbc, "stream-ok", 100);
        StreamingAnalyzer analyzer = new StreamingAnalyzer(false);
        MockMvc mvc = mvc(analyzer);

        MvcResult r = mvc.perform(post("/api/news/" + id + "/analyze/stream"))
                .andExpect(request().asyncStarted())
                .andReturn();
        r.getAsyncResult(5000);
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(body).contains("event:open")
                .contains("event:delta")
                .contains("event:done")
                .contains("边生成边显示")
                .contains("\"cached\":false");
        assertThat(analyzer.calls.get()).isEqualTo(1);
        assertThat(store.findById(id).orElseThrow().analysisStatus()).isEqualTo("done");
    }

    @Test
    @DisplayName("模型失败：已出的增量保留，最后以 error 事件收尾并标 failed")
    void failureAfterOpenEndsWithErrorEvent() throws Exception {
        long id = TestDb.insert(jdbc, "stream-bad", 100);
        MockMvc mvc = mvc(new StreamingAnalyzer(true));

        MvcResult r = mvc.perform(post("/api/news/" + id + "/analyze/stream"))
                .andExpect(request().asyncStarted())
                .andReturn();
        r.getAsyncResult(5000);
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(body).contains("event:error").contains("模型返回异常，稍后再试");
        assertThat(store.findById(id).orElseThrow().analysisStatus()).isEqualTo("failed");
    }

    @Test
    @DisplayName("90 秒内的旧结论走缓存：直接 done，不调模型、不扣次数")
    void freshCacheSkipsModel() throws Exception {
        long id = TestDb.insert(jdbc, "cached", 100);
        jdbc.update("UPDATE news SET analysis_status='done', analysis_json=?, analyzed_at=? WHERE id=?",
                "{\"sentiment\":\"bearish\",\"confidence\":0.7,\"summary\":\"旧结论\"}",
                System.currentTimeMillis() / 1000, id);
        StreamingAnalyzer analyzer = new StreamingAnalyzer(false);
        MockMvc mvc = mvc(analyzer);

        MvcResult r = mvc.perform(post("/api/news/" + id + "/analyze/stream"))
                .andExpect(request().asyncStarted())
                .andReturn();
        r.getAsyncResult(5000);
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);

        assertThat(body).contains("event:done").contains("旧结论").contains("\"cached\":true");
        assertThat(analyzer.calls.get()).isZero();
    }

    private static final class StreamingAnalyzer implements Analyzer {
        private final boolean fails;
        final AtomicInteger calls = new AtomicInteger();

        StreamingAnalyzer(boolean fails) {
            this.fails = fails;
        }

        @Override
        public String id() {
            return "stream-fake";
        }

        @Override
        public String modelName() {
            return "test-model";
        }

        @Override
        public AnalysisResult analyze(News news) {
            throw new UnsupportedOperationException("流式接口不该回落到整包");
        }

        @Override
        public AnalysisResult analyze(News news, Consumer<String> onDelta) {
            calls.incrementAndGet();
            onDelta.accept("{\"sentiment\":\"bullish\",");
            onDelta.accept("\"summary\":\"边生成边显示\"}");
            if (fails) {
                throw new IllegalStateException("boom");
            }
            return new AnalysisResult("bullish", 0.8, "边生成边显示", "",
                    List.of("算力"), List.of(), "test-model");
        }
    }
}
