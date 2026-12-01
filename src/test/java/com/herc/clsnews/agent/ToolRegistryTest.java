package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.agent.tool.GetNewsTool;
import com.herc.clsnews.agent.tool.LatestNewsTool;
import com.herc.clsnews.agent.tool.NewsStatsTool;
import com.herc.clsnews.agent.tool.NewsTool;
import com.herc.clsnews.agent.tool.NewsToolRenderer;
import com.herc.clsnews.agent.tool.RelatedNewsTool;
import com.herc.clsnews.agent.tool.SearchNewsTool;
import com.herc.clsnews.agent.tool.ToolResult;
import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestViews;

/**
 * 工具层的契约测试。
 *
 * <p>这里断言的两类东西都不是"能跑"，而是"对模型可见的形状别变"：
 * 工具名、参数名、required 标记、返回文本里的关键措辞。工具输出本身就是 prompt 的一部分，
 * 改一个空格都可能改变模型行为，所以这批断言比普通单测更该被当成快照对待。
 */
class ToolRegistryTest {

    @TempDir
    Path tmp;

    private JdbcTemplate jdbc;
    private NewsStore store;
    private RagSearchService rag;
    private ToolRegistry tools;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(tmp);
        store = new NewsStore(jdbc);
        rag = mock(RagSearchService.class);
        tools = registry(true);
    }

    private ToolRegistry registry(boolean withRag) {
        NewsToolRenderer renderer = new NewsToolRenderer(TestClock.cst(), TestViews.factory());
        List<NewsTool> list = new ArrayList<>(List.of(
                new LatestNewsTool(store, renderer),
                new SearchNewsTool(store, renderer),
                new GetNewsTool(store, renderer),
                new NewsStatsTool(store)));
        if (withRag) {
            list.add(new RelatedNewsTool(store, rag, renderer));
        }
        return new ToolRegistry(list, new ObjectMapper());
    }

    // ---------------------------------------------------------------- schema

    @Test
    @DisplayName("schema 与 MCP 同名、同序，且只暴露该给的参数")
    void schemaHasFiveTools() {
        JsonNode arr = tools.toolsSchema();
        assertEquals(5, arr.size());

        // OpenAI function-calling 格式：name 在 function 子对象里
        assertThat(arr.get(0).path("type").asText()).isEqualTo("function");
        assertThat(arr.get(0).path("function").path("name").asText()).isEqualTo("latest_news");
        assertThat(arr.get(1).path("function").path("name").asText()).isEqualTo("search_news");
        assertThat(arr.get(2).path("function").path("name").asText()).isEqualTo("get_news");
        assertThat(arr.get(3).path("function").path("name").asText()).isEqualTo("news_stats");
        assertThat(arr.get(4).path("function").path("name").asText()).isEqualTo("find_related_news");

        JsonNode search = arr.get(1).path("function").path("parameters");
        assertThat(search.path("properties").has("q")).isTrue();
        assertThat(search.path("required").toString()).contains("q");
        // limit / before 是可选参数：@ToolParam 默认 required=true，漏写 required=false
        // 会逼模型给它们编一个值，所以这里逐条守住
        assertThat(search.path("required").toString()).doesNotContain("limit");
        assertThat(search.path("required").toString()).doesNotContain("before");

        JsonNode get = arr.get(2).path("function").path("parameters");
        assertThat(get.path("properties").has("id")).isTrue();
        assertThat(get.path("required").toString()).contains("id");
    }

    @Test
    @DisplayName("ToolContext 参数不进 schema —— 模型不该知道它，更不该去填它")
    void toolContextIsNotExposed() {
        for (JsonNode fn : tools.toolsSchema()) {
            String props = fn.path("function").path("parameters").path("properties").toString();
            assertThat(props).doesNotContain("ctx").doesNotContain("toolContext");
        }
    }

    @Test
    @DisplayName("检索工具未注册时 schema 只有四个")
    void relatedToolOnlyWhenRegistered() {
        JsonNode arr = registry(false).toolsSchema();
        assertEquals(4, arr.size());
        for (JsonNode fn : arr) {
            assertThat(fn.path("function").path("name").asText()).isNotEqualTo("find_related_news");
        }
    }

    @Test
    @DisplayName("工具重名启动即失败，而不是静默覆盖")
    void duplicateToolNameFailsFast() {
        NewsToolRenderer renderer = new NewsToolRenderer(TestClock.cst(), TestViews.factory());
        assertThrows(IllegalStateException.class, () -> new ToolRegistry(
                List.of(new LatestNewsTool(store, renderer), new LatestNewsTool(store, renderer)),
                new ObjectMapper()));
    }

    // ---------------------------------------------------------------- 执行

    @Test
    @DisplayName("search_news 命中返回带 #id 的结果，并登记引用白名单")
    void searchHits() {
        long id = TestDb.insert(jdbc, "item-a", "英伟达发布新芯片", "正文", 1700000000);
        ToolResult r = tools.execute("search_news", "{\"q\":\"英伟达\"}");

        assertThat(r.text()).contains("#" + id).contains("英伟达");
        // 引用不再靠正则从文本里扫：工具明确给出 id
        assertThat(r.citedIds()).contains(id);
        assertThat(r.stepHint()).isEqualTo("搜「英伟达」");
    }

    @Test
    @DisplayName("search_news 未命中返回明确提示")
    void searchMiss() {
        assertThat(tools.execute("search_news", "{\"q\":\"不存在的词xyz\"}").text())
                .contains("没有匹配");
    }

    @Test
    @DisplayName("search_news 缺 q 由框架拦下，空白 q 由工具自己拦下")
    void searchRequiresQ() {
        // 缺参数：required=true 交给 MethodToolCallback 校验，异常类型从 IllegalStateException
        // 变成框架的 ToolExecutionException（同样是 RuntimeException，循环照样兜住）
        assertThrows(RuntimeException.class, () -> tools.execute("search_news", "{}"));
        // 给了空白串：框架认为"有值"，必须由工具自己拒绝，否则 LIKE '%%' 会变成全表扫描。
        // 异常会被框架包一层，但 message 保留原文 —— 模型看到的仍然是能照着改的中文
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> tools.execute("search_news", "{\"q\":\"   \"}"));
        assertThat(e.getMessage()).contains("q 不能为空");
    }

    @Test
    @DisplayName("get_news 命中返回完整正文并登记引用")
    void getNewsHits() {
        long id = TestDb.insert(jdbc, "item-b", "标题", "完整正文内容", 1700000000);
        ToolResult r = tools.execute("get_news", "{\"id\":" + id + "}");

        assertThat(r.text()).contains("#" + id).contains("完整正文内容");
        assertThat(r.citedIds()).containsExactly(id);
    }

    @Test
    @DisplayName("get_news 不命中返回明确提示，不登记引用")
    void getNewsMiss() {
        ToolResult r = tools.execute("get_news", "{\"id\":999999}");
        assertThat(r.text()).contains("没有 id=999999");
        assertThat(r.citedIds()).isEmpty();
    }

    @Test
    @DisplayName("news_stats 返回计数")
    void statsCounts() {
        TestDb.insert(jdbc, "item-c", "标题", "正文", 1700000000);
        assertThat(tools.execute("news_stats", "{}").text()).contains("新闻总数: 1");
    }

    @Test
    @DisplayName("latest_news 按倒序返回")
    void latestOrders() {
        TestDb.insert(jdbc, "item-old", "旧新闻", "正文", 1700000000);
        TestDb.insert(jdbc, "item-new", "新新闻", "正文", 1700000100);
        String out = tools.execute("latest_news", "{\"limit\":10}").text();
        assertThat(out.indexOf("新新闻")).isLessThan(out.indexOf("旧新闻"));
    }

    @Test
    @DisplayName("未知工具抛异常")
    void unknownToolThrows() {
        assertThrows(IllegalStateException.class, () -> tools.execute("delete_everything", "{}"));
    }

    // ---------------------------------------------------------------- 语义检索

    @Test
    @DisplayName("find_related_news 按检索名次回查正文并带上 #id")
    void relatedRendersInRankOrder() {
        long older = TestDb.insert(jdbc, "rel-old", "液冷服务器收入增长", "正文", 1700000000);
        long newer = TestDb.insert(jdbc, "rel-new", "液冷服务器概念活跃", "正文", 1700000100);
        // 检索故意给「旧的那条排第一」，输出顺序必须跟检索一致而不是 id 顺序
        when(rag.search(eq("服务器散热"), isNull(), isNull(), eq(5), eq("hybrid")))
                .thenReturn(new RagSearchService.Result(List.of(
                        new RagSearchService.Item(older, "液冷服务器收入增长", 1700000000, "正文", 0.03, null, 1),
                        new RagSearchService.Item(newer, "液冷服务器概念活跃", 1700000100, "正文", 0.02, null, 2)
                ), false, ""));

        ToolResult r = tools.execute("find_related_news", "{\"query\":\"服务器散热\"}");

        assertThat(r.text()).contains("#" + older).contains("#" + newer);
        assertThat(r.text().indexOf("#" + older)).isLessThan(r.text().indexOf("#" + newer));
        assertThat(r.text()).contains("命中 2 条");
        assertThat(r.citedIds()).containsExactly(older, newer);
    }

    @Test
    @DisplayName("检索降级时把原因写进工具返回")
    void relatedShowsDegradeNote() {
        long id = TestDb.insert(jdbc, "rel-x", "标题", "正文", 1700000000);
        when(rag.search(anyString(), isNull(), isNull(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(
                        new RagSearchService.Item(id, "标题", 1700000000, "正文", 0.03, 1, null)
                ), true, "embedding 未配置，已退回关键词检索"));

        assertThat(tools.execute("find_related_news", "{\"query\":\"随便\"}").text())
                .contains("已退回关键词检索");
    }

    @Test
    @DisplayName("最高相似度偏低时提醒模型别把弱候选当依据")
    void relatedWarnsOnWeakVector() {
        long id = TestDb.insert(jdbc, "rel-w", "标题", "正文", 1700000000);
        when(rag.search(anyString(), isNull(), isNull(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(
                        new RagSearchService.Item(id, "标题", 1700000000, "正文", 0.02, null, 1)
                ), false, "", 0.52));

        assertThat(tools.execute("find_related_news", "{\"query\":\"库里没有的东西\"}").text())
                .contains("未确认与问题相关").contains("0.52");
    }

    @Test
    @DisplayName("相似度足够时不加弱候选提醒")
    void relatedNoWarningWhenStrong() {
        long id = TestDb.insert(jdbc, "rel-s", "标题", "正文", 1700000000);
        when(rag.search(anyString(), isNull(), isNull(), anyInt(), anyString()))
                .thenReturn(new RagSearchService.Result(List.of(
                        new RagSearchService.Item(id, "标题", 1700000000, "正文", 0.02, null, 1)
                ), false, "", 0.68));

        assertThat(tools.execute("find_related_news", "{\"query\":\"液冷\"}").text())
                .doesNotContain("未确认与问题相关");
    }

    @Test
    @DisplayName("日期格式不对时抛异常让模型自己改，而不是静默忽略")
    void relatedRejectsBadDate() {
        // 框架会把它包成 ToolExecutionException，但 message 仍是原文 ——
        // 这条断言真正守住的是"模型拿到的是能照着改的话"，而不是异常类名
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> tools.execute("find_related_news", "{\"query\":\"x\",\"from\":\"2026/11/01\"}"));
        assertThat(e.getMessage()).contains("yyyy-MM-dd").contains("2026/11/01");
    }
}
