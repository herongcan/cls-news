package com.herc.clsnews.agent;

import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.core.util.Separators;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.agent.tool.GetNewsTool;
import com.herc.clsnews.agent.tool.LatestNewsTool;
import com.herc.clsnews.agent.tool.NewsStatsTool;
import com.herc.clsnews.agent.tool.NewsToolRenderer;
import com.herc.clsnews.agent.tool.RelatedNewsTool;
import com.herc.clsnews.agent.tool.SearchNewsTool;
import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestViews;

/**
 * {@code tools/mcp/tools.json} 是 MCP server 的工具清单，内容必须和注解逐字一致。
 *
 * <p>它由这个测试维护，而不是手写：手写的那份永远不跟着注解改。改了工具注解后
 * 这个测试会失败并打印差异，按提示重新生成即可（生成物要跟着一起提交）。
 */
class McpToolsManifestTest {

    private static final Path MANIFEST = Path.of("tools", "mcp", "tools.json");

    private static final String REGENERATE =
            "./mvnw test -Dtest=McpToolsManifestTest -DupdateMcpTools=true";

    @TempDir
    Path tmp;

    private NewsStore store;

    private NewsToolRenderer renderer;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate jdbc = TestDb.create(tmp);
        store = new NewsStore(jdbc);
        renderer = new NewsToolRenderer(TestClock.cst(), TestViews.factory());
    }

    @Test
    @DisplayName("tools.json 与工具注解一致（不一致时按提示重新生成）")
    void manifestMatchesAnnotations() throws Exception {
        String actual = render();

        if (Boolean.getBoolean("updateMcpTools")) {
            Files.createDirectories(MANIFEST.getParent());
            Files.writeString(MANIFEST, actual, StandardCharsets.UTF_8);
            return;
        }

        assertThat(MANIFEST).as("缺少 %s，先运行 %s 生成", MANIFEST, REGENERATE).exists();
        assertThat(Files.readString(MANIFEST, StandardCharsets.UTF_8))
                .as("tools.json 与注解不一致，重新生成：%s", REGENERATE)
                .isEqualTo(actual);
    }

    @Test
    @DisplayName("只导出能走只读 HTTP 的工具：语义检索不在清单里")
    void skipsToolsWithoutHttpEquivalent() {
        String json = render();

        assertThat(json).contains("latest_news", "search_news", "get_news", "news_stats");
        // MCP 只能 GET /api/**，把它写进清单等于对模型宣告一个调不动的工具
        assertThat(json).doesNotContain("find_related_news");
    }

    /** 带上语义检索工具一起渲染，顺便证明过滤发生在清单生成侧而不是调用侧。 */
    private String render() {
        ToolRegistry registry = new ToolRegistry(List.of(
                new LatestNewsTool(store, renderer),
                new SearchNewsTool(store, renderer),
                new GetNewsTool(store, renderer),
                new NewsStatsTool(store),
                new RelatedNewsTool(store, mock(RagSearchService.class), renderer)),
                new ObjectMapper());
        try {
            return new ObjectMapper().writer(prettyPrinter()).writeValueAsString(registry.mcpTools()) + "\n";
        } catch (Exception e) {
            throw new IllegalStateException("MCP 清单序列化失败", e);
        }
    }

    /** Jackson 默认输出 {@code "key" : value} 与多行空对象，这里调成手写时的那种样子，diff 才好读。 */
    private static DefaultPrettyPrinter prettyPrinter() {
        DefaultIndenter indent = new DefaultIndenter("  ", "\n");
        Separators sep = Separators.createDefaultInstance()
                .withObjectFieldValueSpacing(Separators.Spacing.AFTER)
                .withObjectEmptySeparator("");
        return new DefaultPrettyPrinter()
                .withSeparators(sep)
                .withObjectIndenter(indent)
                .withArrayIndenter(indent);
    }
}
