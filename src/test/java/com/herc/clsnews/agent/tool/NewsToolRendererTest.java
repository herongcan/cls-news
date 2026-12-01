package com.herc.clsnews.agent.tool;

import com.herc.clsnews.model.News;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestViews;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工具输出文本的快照。
 *
 * <p>这段文字会原样进 prompt，改一个空格都可能改变模型回答的语气或长度，
 * 所以断言整段字符串而不是 contains —— 真需要改的时候，看到 diff 才是目的。
 */
class NewsToolRendererTest {

    private static final long T = 1_700_000_000L; // 北京时间 2023-11-15 06:13:20

    private final NewsToolRenderer renderer = new NewsToolRenderer(TestClock.cst(), TestViews.factory());

    @Test
    @DisplayName("单条渲染：编号、时间、级别、标题、正文、状态、结论各占一行")
    void oneRendersAllLines() {
        News n = news(12, "沪指收涨 1.2%", "两市成交额放大至 1.6 万亿。", "done",
                "{\"sentiment\":\"bullish\"}");

        assertThat(renderer.one(n, true)).isEqualTo("""
                #12  2023-11-15 06:13:20  [A] 沪指收涨 1.2%
                两市成交额放大至 1.6 万亿。
                分析: done
                结论: {"sentiment":"bullish"}""");
    }

    @Test
    @DisplayName("不给结论时只剩三行（列表页口径）")
    void oneWithoutAnalysis() {
        News n = news(13, "标题", "正文", "pending", null);

        assertThat(renderer.one(n, false)).isEqualTo("""
                #13  2023-11-15 06:13:20  [A] 标题
                正文
                分析: pending""");
    }

    @Test
    @DisplayName("空字段用占位符，别让模型看到 null 或空行")
    void placeholders() {
        News n = new News(1, "item", null, null, null, 0L, null, "[]", 0L, null, null, null, null);

        assertThat(renderer.one(n, false)).isEqualTo("""
                #1  -  [-] (无标题)
                -
                分析: -""");
    }

    @Test
    @DisplayName("正文超 600 字截断，末尾留省略号")
    void bodyClipped() {
        String body = "长".repeat(NewsToolRenderer.TEXT_CHARS + 50);

        String out = renderer.one(news(1, "标题", body, "pending", null), false);

        assertThat(out).contains("长".repeat(NewsToolRenderer.TEXT_CHARS) + "…");
        assertThat(out).doesNotContain("长".repeat(NewsToolRenderer.TEXT_CHARS + 1));
    }

    @Test
    @DisplayName("多条渲染按总预算截断，并明说「后面还有」")
    void manyStopsAtBudget() {
        String body = "长".repeat(NewsToolRenderer.TEXT_CHARS);
        // 每条约 640 字，8000 的预算装不下 20 条
        List<News> items = java.util.stream.LongStream.rangeClosed(1, 20)
                .mapToObj(i -> news(i, "第" + i + "条", body, "pending", null))
                .toList();

        String out = renderer.many(items);

        assertThat(out.length()).isLessThanOrEqualTo(NewsToolRenderer.MAX_CHARS + 200);
        assertThat(out).contains("[已省略后续条目：单次返回有字符上限");
        assertThat(out).startsWith("#1");
    }

    @Test
    @DisplayName("单条就超预算时仍然整条给出，不截正文中间")
    void manyKeepsFirstItemWhole() {
        String out = renderer.many(List.of(news(1, "标题", "短正文", "pending", null),
                news(2, "标题", "短正文", "pending", null)));

        assertThat(out).doesNotContain("已省略");
        assertThat(out.split("\n\n")).hasSize(2);
    }

    @Test
    @DisplayName("clip 只在超长时加尾巴，长度算的是原始字符数")
    void clip() {
        String shortText = "短";
        assertThat(renderer.clip(shortText)).isEqualTo(shortText);

        String longText = "长".repeat(NewsToolRenderer.MAX_CHARS + 5);
        String clipped = renderer.clip(longText);
        assertThat(clipped).startsWith("长".repeat(NewsToolRenderer.MAX_CHARS))
                .contains("[已截断，共 " + longText.length() + " 字符]");
    }

    private static News news(long id, String title, String content, String status, String analysisJson) {
        return new News(id, "item-" + id, title, content, "https://example.com/" + id, T, "A",
                "[]", 0L, status, analysisJson, null, "deepseek-flash");
    }
}
