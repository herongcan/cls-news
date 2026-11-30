package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.support.TestDb;
import com.herc.clsnews.store.NewsStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ToolRegistryTest {

    @TempDir
    Path tmp;

    private JdbcTemplate jdbc;
    private ToolRegistry tools;
    private AppProps props;
    private RagSearchService rag;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(tmp);
        props = new AppProps();
        rag = mock(RagSearchService.class);
        tools = new ToolRegistry(new NewsStore(jdbc), new ObjectMapper(), rag, props);
    }

    @Test
    @DisplayName("检索关闭时 schema 含四个工具，与 MCP 同名")
    void schemaHasFourTools() {
        // 开关的代码默认值是开，这里必须显式关掉：这条断言的是「关掉时不多给工具」
        props.getRag().setSearchEnabled(false);
        JsonNode arr = tools.toolsSchema();
        assertEquals(4, arr.size());
        // OpenAI function-calling 格式：name 在 function 子对象里
        assertThat(arr.get(0).path("type").asText()).isEqualTo("function");
        assertThat(arr.get(0).path("function").path("name").asText()).isEqualTo("latest_news");
        assertThat(arr.get(1).path("function").path("name").asText()).isEqualTo("search_news");
        assertThat(arr.get(2).path("function").path("name").asText()).isEqualTo("get_news");
        assertThat(arr.get(3).path("function").path("name").asText()).isEqualTo("news_stats");

        // search_news 的 q 必须标 required
        JsonNode search = arr.get(1).path("function").path("parameters");
        assertThat(search.path("required").toString()).contains("q");
        // get_news 的 id 必须标 required
        JsonNode get = arr.get(2).path("function").path("parameters");
        assertThat(get.path("required").toString()).contains("id");
    }

    @Test
    @DisplayName("search_news 命中返回带 #id 的结果")
    void searchHits() {
        long id = TestDb.insert(jdbc, "item-a", "英伟达发布新芯片", "正文", 1700000000);
        String out = tools.execute("search_news", "{\"q\":\"英伟达\"}");
        assertThat(out).contains("#" + id);
        assertThat(out).contains("英伟达");
    }

    @Test
    @DisplayName("search_news 未命中返回明确提示")
    void searchMiss() {
        String out = tools.execute("search_news", "{\"q\":\"不存在的词xyz\"}");
        assertThat(out).contains("没有匹配");
    }

    @Test
    @DisplayName("search_news 缺 q 抛异常")
    void searchRequiresQ() {
        assertThrows(IllegalStateException.class, () -> tools.execute("search_news", "{}"));
    }

    @Test
    @DisplayName("get_news 命中返回完整正文")
    void getNewsHits() {
        long id = TestDb.insert(jdbc, "item-b", "标题", "完整正文内容", 1700000000);
        String out = tools.execute("get_news", "{\"id\":" + id + "}");
        assertThat(out).contains("#" + id);
        assertThat(out).contains("完整正文内容");
    }

    @Test
    @DisplayName("get_news 不命中返回明确提示")
    void getNewsMiss() {
        String out = tools.execute("get_news", "{\"id\":999999}");
        assertThat(out).contains("没有 id=999999");
    }

    @Test
    @DisplayName("news_stats 返回计数")
    void statsCounts() {
        TestDb.insert(jdbc, "item-c", "标题", "正文", 1700000000);
        String out = tools.execute("news_stats", "{}");
        assertThat(out).contains("新闻总数: 1");
    }

    @Test
    @DisplayName("latest_news 按倒序返回")
    void latestOrders() {
        TestDb.insert(jdbc, "item-old", "旧新闻", "正文", 1700000000);
        TestDb.insert(jdbc, "item-new", "新新闻", "正文", 1700000100);
        String out = tools.execute("latest_news", "{\"limit\":10}");
        assertThat(out.indexOf("新新闻")).isLessThan(out.indexOf("旧新闻"));
    }

    @Test
    @DisplayName("未知工具抛异常")
    void unknownToolThrows() {
        assertThrows(IllegalStateException.class, () -> tools.execute("delete_everything", "{}"));
    }

    @Test
    @DisplayName("语义检索开启后多出第五个工具，query 必填")
    void relatedToolOnlyWhenSearchEnabled() {
        props.getRag().setSearchEnabled(false);
        assertEquals(4, tools.toolsSchema().size());

        props.getRag().setSearchEnabled(true);
        JsonNode arr = tools.toolsSchema();

        assertEquals(5, arr.size());
        JsonNode fn = arr.get(4).path("function");
        assertThat(fn.path("name").asText()).isEqualTo("find_related_news");
        assertThat(fn.path("parameters").path("required").toString()).contains("query");
    }

    @Test
    @DisplayName("find_related_news 按检索名次回查正文并带上 #id")
    void relatedRendersInRankOrder() {
        long older = TestDb.insert(jdbc, "rel-old", "液冷服务器收入增长", "正文", 1700000000);
        long newer = TestDb.insert(jdbc, "rel-new", "液冷服务器概念活跃", "正文", 1700000100);
        props.getRag().setSearchEnabled(true);
        // 检索故意给「旧的那条排第一」，输出顺序必须跟检索一致而不是 id 顺序
        when(rag.search(eq("服务器散热"), isNull(), isNull(), eq(5), eq("hybrid")))
                .thenReturn(new RagSearchService.Result(List.of(
                        new RagSearchService.Item(older, "液冷服务器收入增长", 1700000000, "正文", 0.03, null, 1),
                        new RagSearchService.Item(newer, "液冷服务器概念活跃", 1700000100, "正文", 0.02, null, 2)
                ), false, ""));

        String out = tools.execute("find_related_news", "{\"query\":\"服务器散热\"}");

        assertThat(out).contains("#" + older).contains("#" + newer);
        assertThat(out.indexOf("#" + older)).isLessThan(out.indexOf("#" + newer));
        assertThat(out).contains("命中 2 条");
    }

    @Test
    @DisplayName("检索降级时把原因写进工具返回")
    void relatedShowsDegradeNote() {
        long id = TestDb.insert(jdbc, "rel-x", "标题", "正文", 1700000000);
        props.getRag().setSearchEnabled(true);
        when(rag.search(anyString(), isNull(), isNull(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(
                        new RagSearchService.Item(id, "标题", 1700000000, "正文", 0.03, 1, null)
                ), true, "embedding 未配置，已退回关键词检索"));

        String out = tools.execute("find_related_news", "{\"query\":\"随便\"}");

        assertThat(out).contains("已退回关键词检索");
    }

    @Test
    @DisplayName("最高相似度偏低时提醒模型别把弱候选当依据")
    void relatedWarnsOnWeakVector() {
        long id = TestDb.insert(jdbc, "rel-w", "标题", "正文", 1700000000);
        props.getRag().setSearchEnabled(true);
        when(rag.search(anyString(), isNull(), isNull(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(
                        new RagSearchService.Item(id, "标题", 1700000000, "正文", 0.02, null, 1)
                ), false, "", 0.52));

        String out = tools.execute("find_related_news", "{\"query\":\"库里没有的东西\"}");

        assertThat(out).contains("未确认与问题相关").contains("0.52");
    }

    @Test
    @DisplayName("相似度足够时不加弱候选提醒")
    void relatedNoWarningWhenStrong() {
        long id = TestDb.insert(jdbc, "rel-s", "标题", "正文", 1700000000);
        props.getRag().setSearchEnabled(true);
        when(rag.search(anyString(), isNull(), isNull(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(
                        new RagSearchService.Item(id, "标题", 1700000000, "正文", 0.02, null, 1)
                ), false, "", 0.68));

        String out = tools.execute("find_related_news", "{\"query\":\"液冷\"}");

        assertThat(out).doesNotContain("未确认与问题相关");
    }

    @Test
    @DisplayName("日期格式不对时抛异常让模型自己改，而不是静默忽略")
    void relatedRejectsBadDate() {
        props.getRag().setSearchEnabled(true);
        assertThrows(IllegalStateException.class,
                () -> tools.execute("find_related_news", "{\"query\":\"x\",\"from\":\"2026/11/01\"}"));
    }

    @Test
    @DisplayName("开关关闭时直接调用该工具会报错")
    void relatedRejectedWhenDisabled() {
        props.getRag().setSearchEnabled(false);
        assertThrows(IllegalStateException.class,
                () -> tools.execute("find_related_news", "{\"query\":\"x\"}"));
    }
}
