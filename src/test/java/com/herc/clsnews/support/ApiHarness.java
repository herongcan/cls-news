package com.herc.clsnews.support;

import com.herc.clsnews.web.ApiExceptionHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.ai.AnalysisResult;
import com.herc.clsnews.ai.AnalysisService;
import com.herc.clsnews.ai.Analyzer;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.job.IngestJob;
import com.herc.clsnews.model.News;
import com.herc.clsnews.read.NewsViewFactory;
import com.herc.clsnews.source.NewsSource;
import com.herc.clsnews.source.Sources;
import com.herc.clsnews.store.AccessLogStore;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.store.SettingsStore;
import com.herc.clsnews.store.VisitStore;
import com.herc.clsnews.web.AgentStreams;
import com.herc.clsnews.web.AnalysisController;
import com.herc.clsnews.web.NewsFeedController;
import com.herc.clsnews.web.StatusController;
import com.herc.clsnews.web.StatusReport;
import com.herc.clsnews.web.VisitController;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

public final class ApiHarness {

    public final JdbcTemplate jdbc;
    public final NewsStore store;
    public final AppProps props;
    public final ObjectMapper mapper = new ObjectMapper();
    public final MockMvc mvc;

    private ApiHarness(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.store = new NewsStore(jdbc);
        this.props = new AppProps();
        Clock clock = TestClock.cst();

        // 采集任务与数据源只用于 /api/status 的几个展示字段，不需要真实现
        IngestJob ingest = mock(IngestJob.class);
        NewsSource source = mock(NewsSource.class);
        when(source.id()).thenReturn("test");
        when(source.label()).thenReturn("test");
        props.setSource("test");

        AnalysisService analysis = TestAnalysis.service(store, new StubAnalyzer(), props, clock);
        NewsViewFactory views = new NewsViewFactory(mapper, props);
        VisitStore visits = new VisitStore(jdbc, clock);
        AccessLogStore access = new AccessLogStore(jdbc, clock);
        StatusReport report = new StatusReport(store, visits, ingest,
                new Sources(List.of(source), props), analysis, props, clock,
                new SettingsStore(jdbc, props));

        // 按职责拆开的四个控制器：信息流 / 分析动作 / 状态快照 / 访客
        this.mvc = MockMvcBuilders.standaloneSetup(
                        new NewsFeedController(store, views, report, clock),
                        new AnalysisController(store, analysis, views, props, new AgentStreams()),
                        new StatusController(report),
                        new VisitController(visits, access, props, clock))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    public static ApiHarness create(Path dir) throws Exception {
        return new ApiHarness(TestDb.create(dir));
    }

    public long insert(String itemId, String title, String content, long publishTime) {
        return TestDb.insert(jdbc, itemId, title, content, publishTime);
    }

    public long insert(String itemId, long publishTime) {
        return TestDb.insert(jdbc, itemId, publishTime);
    }

    public long insertAnalyzed(String itemId, String analysisJson) {
        long id = TestDb.insert(jdbc, itemId, 100);
        jdbc.update("UPDATE news SET analysis_status='done', analysis_json=?, analyzed_at=? WHERE id=?",
                analysisJson, System.currentTimeMillis() / 1000, id);
        return id;
    }

    public JsonNode getJson(String path, String... params) throws Exception {
        MockHttpServletRequestBuilder b = get(path);
        for (int i = 0; i + 1 < params.length; i += 2) {
            b = b.param(params[i], params[i + 1]);
        }
        String body = mvc.perform(b).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(body);
    }

    private static final class StubAnalyzer implements Analyzer {
        @Override
        public String id() {
            return "stub";
        }

        @Override
        public AnalysisResult analyze(News news) {
            throw new UnsupportedOperationException("接口用例不该真的调模型");
        }

        @Override
        public String modelName() {
            return "stub";
        }
    }
}
