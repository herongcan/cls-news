package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.support.TestDb;
import com.herc.clsnews.store.NewsStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 四个工具的 schema 与执行。
 *
 * <p>要钉死两件事：
 * <ol>
 *   <li>schema 与 MCP 同名同参数（{@code latest_news/search_news/get_news/news_stats}），
 *       且 {@code search_news} 的 {@code q}、{@code get_news} 的 {@code id} 标了 required</li>
 *   <li>执行真的打库：search 命中、get_news 命中/不命中、stats 计数</li>
 * </ol>
 */
class ToolRegistryTest {

    @TempDir
    Path tmp;

    private JdbcTemplate jdbc;
    private ToolRegistry tools;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(tmp);
        tools = new ToolRegistry(new NewsStore(jdbc), new ObjectMapper());
    }

    @Test
    @DisplayName("schema 含四个工具，与 MCP 同名")
    void schemaHasFourTools() {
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
}
