package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.rag.EmbeddingClient;
import com.herc.clsnews.rag.NewsIndexer;
import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Path;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class RagApiTest {

    @TempDir
    Path dir;

    private AppProps props;
    private EmbeddingClient embedding;
    private RagSearchService search;
    private NewsIndexer indexer;
    private NewsStore store;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
        props = new AppProps();
        embedding = mock(EmbeddingClient.class);
        when(embedding.ready()).thenReturn(true);
        when(embedding.indexVersion()).thenReturn("v1");
        when(embedding.modelName()).thenReturn("BAAI/bge-m3");
        when(embedding.dimensions()).thenReturn(1024);
        search = mock(RagSearchService.class);
        when(search.search(anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(), false, ""));
        indexer = mock(NewsIndexer.class);
        rebuild();
    }

    // 限次额度是构造时读进 SearchThrottle 的，改配置后必须重建 controller 才生效
    private void rebuild() {
        mvc = MockMvcBuilders.standaloneSetup(new RagController(
                props, search, indexer, embedding, store,
                new SearchThrottle(props, System::currentTimeMillis)))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test
    void 检索开关关闭时返回503() throws Exception {
        // 代码默认值是开，这里显式关：断言的是「关掉就 503」，不是默认值本身
        props.getRag().setSearchEnabled(false);
        mvc.perform(get("/api/rag/search").param("q", "降准"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void 开启后返回条目与两路名次() throws Exception {
        props.getRag().setSearchEnabled(true);
        RagSearchService.Item item = new RagSearchService.Item(
                7L, "央行降准", 1_763_000_000L, "摘要", 0.0325, 0.6731, 2, 1);
        when(search.search(anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(item), false, ""));

        mvc.perform(get("/api/rag/search").param("q", "降准").param("limit", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(7))
                .andExpect(jsonPath("$.items[0].keywordRank").value(2))
                .andExpect(jsonPath("$.items[0].vectorRank").value(1))
                .andExpect(jsonPath("$.items[0].vectorScore").value(0.6731))
                .andExpect(jsonPath("$.degraded").value(false));
    }

    @Test
    void 日期格式非法返回400() throws Exception {
        props.getRag().setSearchEnabled(true);

        mvc.perform(get("/api/rag/search").param("q", "降准").param("from", "2026/11/01"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void 降级时把原因带回响应() throws Exception {
        props.getRag().setSearchEnabled(true);
        when(search.search(anyString(), any(), any(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(), true, "向量检索失败，已退回关键词检索"));

        mvc.perform(get("/api/rag/search").param("q", "降准"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.degraded").value(true))
                .andExpect(jsonPath("$.note").value("向量检索失败，已退回关键词检索"));
    }

    @Test
    void 索引开关关闭时手动触发返回503() throws Exception {
        mvc.perform(post("/api/rag/index"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void 索引开启时返回本轮写入条数与状态() throws Exception {
        props.getRag().setIndexEnabled(true);
        when(indexer.runBatch(anyInt())).thenReturn(16);

        mvc.perform(post("/api/rag/index").param("limit", "16"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(16))
                .andExpect(jsonPath("$.indexVersion").value("v1"))
                .andExpect(jsonPath("$.embeddingReady").value(true));
    }

    @Test
    void 状态接口包含索引版本与积压数() throws Exception {
        mvc.perform(get("/api/rag/state"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("BAAI/bge-m3"))
                .andExpect(jsonPath("$.dimensions").value(1024))
                .andExpect(jsonPath("$.pending").isNumber())
                .andExpect(jsonPath("$.embedded").value(0));
    }

    @Test
    void 超过每分钟额度返回429() throws Exception {
        props.getRag().setSearchEnabled(true);
        props.getRag().setSearchPerMinute(2);
        props.getRag().setSearchGlobalPerMinute(0);
        rebuild();

        for (int i = 0; i < 2; i++) {
            mvc.perform(get("/api/rag/search").param("q", "降准")
                            .requestAttr(BasicAuthFilter.USER_ATTR, "alice"))
                    .andExpect(status().isOk());
        }
        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "alice"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("2 次")));
    }

    @Test
    void 额度按账号分开算() throws Exception {
        props.getRag().setSearchEnabled(true);
        props.getRag().setSearchPerMinute(1);
        props.getRag().setSearchGlobalPerMinute(0);
        rebuild();

        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "alice"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "alice"))
                .andExpect(status().isTooManyRequests());
        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "bob"))
                .andExpect(status().isOk());
    }

    @Test
    void 全局额度用尽后所有人都被拒() throws Exception {
        props.getRag().setSearchEnabled(true);
        props.getRag().setSearchPerMinute(0);
        props.getRag().setSearchGlobalPerMinute(1);
        rebuild();

        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "alice"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "bob"))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void 额度为0时不限次() throws Exception {
        props.getRag().setSearchEnabled(true);
        props.getRag().setSearchPerMinute(0);
        props.getRag().setSearchGlobalPerMinute(0);
        rebuild();

        for (int i = 0; i < 5; i++) {
            mvc.perform(get("/api/rag/search").param("q", "降准")
                            .requestAttr(BasicAuthFilter.USER_ATTR, "alice"))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void 游客按IP限次而不是共用账号() throws Exception {
        props.getRag().setSearchEnabled(true);
        props.getRag().setSearchPerMinute(1);
        props.getRag().setSearchGlobalPerMinute(0);
        rebuild();

        // 游客是所有人共用的一个密码：按账号计等于全站访客共享额度，一个人刷完其他人全被拒
        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.ROLE_ATTR, "guest")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "guest")
                        .with(req -> {
                            req.setRemoteAddr("1.1.1.1");
                            return req;
                        }))
                .andExpect(status().isOk());
        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.ROLE_ATTR, "guest")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "guest")
                        .with(req -> {
                            req.setRemoteAddr("1.1.1.1");
                            return req;
                        }))
                .andExpect(status().isTooManyRequests());
        // 换个 IP 的游客不该被上一个游客刷掉的额度挡住
        mvc.perform(get("/api/rag/search").param("q", "降准")
                        .requestAttr(BasicAuthFilter.ROLE_ATTR, "guest")
                        .requestAttr(BasicAuthFilter.USER_ATTR, "guest")
                        .with(req -> {
                            req.setRemoteAddr("2.2.2.2");
                            return req;
                        }))
                .andExpect(status().isOk());
    }
}
