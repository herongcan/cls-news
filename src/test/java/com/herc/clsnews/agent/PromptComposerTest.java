package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.agent.tool.GetNewsTool;
import com.herc.clsnews.agent.tool.LatestNewsTool;
import com.herc.clsnews.agent.tool.NewsStatsTool;
import com.herc.clsnews.agent.tool.NewsTool;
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
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestViews;

class PromptComposerTest {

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

    private ToolRegistry registry(NewsTool... extra) {
        List<NewsTool> tools = new java.util.ArrayList<>(List.of(
                new LatestNewsTool(store, renderer),
                new SearchNewsTool(store, renderer),
                new GetNewsTool(store, renderer),
                new NewsStatsTool(store)));
        tools.addAll(List.of(extra));
        return new ToolRegistry(tools, new ObjectMapper());
    }

    @Test
    @DisplayName("模板里的 {{tools}} 被换成注册顺序下的工具名，不留占位符")
    void fillsToolListFromRegistry() {
        String prompt = new PromptComposer(registry()).system();

        assertThat(prompt)
                .contains("你可以用工具（latest_news / search_news / get_news / news_stats）查电报。")
                .doesNotContain("{{", "}}");
    }

    @Test
    @DisplayName("有独立段落的工具不出现在工具名那一行，段落追加在末尾")
    void sectionToolsAreNotListedByName() {
        String prompt = new PromptComposer(
                registry(new RelatedNewsTool(store, mock(RagSearchService.class), renderer))).system();

        assertThat(prompt).contains("latest_news / search_news / get_news / news_stats）查电报。");
        // 段落自己会介绍 find_related_news，再列一次就成了同一件事说两遍
        assertThat(prompt).doesNotContain("news_stats / find_related_news");
        assertThat(prompt).endsWith("不要挑几条相近的凑成答案。");
    }

    @Test
    @DisplayName("新增工具只要实现 promptSection，提示词自动跟上，不用改装配代码")
    void newToolJoinsWithoutTouchingComposer() {
        FakeTrendTool fake = new FakeTrendTool();

        String prompt = new PromptComposer(registry(fake)).system();

        assertThat(prompt).contains("latest_news / search_news / get_news / news_stats）");
        assertThat(prompt).doesNotContain("fake_trend）");
        assertThat(prompt).endsWith("9. 假工具段落");
        // schema 与提示词同源：同一批 Bean 里有的，模型就能调
        assertThat(new ToolRegistry(List.of(fake), new ObjectMapper()).toolsSchema().toString())
                .contains("fake_trend");
    }

    @Test
    @DisplayName("工具全被关掉时占位符留空，而不是把 {{tools}} 原样发给模型")
    void emptyRegistryLeavesNoPlaceholder() {
        String prompt = new PromptComposer(new ToolRegistry(List.of(), new ObjectMapper())).system();

        assertThat(prompt).contains("你可以用工具（）查电报。").doesNotContain("{{");
    }

    /** 假工具：证明「加一个类」就够，装配层不认识它。 */
    static class FakeTrendTool implements NewsTool {

        @Tool(name = "fake_trend", description = "测试用")
        public String trend() {
            return "";
        }

        @Override
        public String promptSection() {
            return "9. 假工具段落";
        }
    }
}
