package com.herc.clsnews.read;

import com.fasterxml.jackson.databind.JsonNode;
import com.herc.clsnews.classify.NewsBoard;
import com.herc.clsnews.model.News;
import com.herc.clsnews.support.TestViews;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 读模型的拼装规则。这些断言关于「页面上看到的到底是什么」，
 * 不是关于「方法能不能跑」——尤其是正文截断与标签判定这两处，
 * 以前写在控制器的私有方法里，只能靠手工点页面验证。
 */
class NewsViewFactoryTest {

    private static final String LONG_BODY = "昨天的行情回顾与今日开盘前瞻，" + "市场情绪偏谨慎。".repeat(8);

    @Test
    @DisplayName("关全文时正文截到 60 字并加省略号")
    void previewTruncatesBody() {
        NewsView v = TestViews.preview().display(news(LONG_BODY, null));

        assertThat(v.text()).hasSize(NewsViewFactory.PREVIEW_CHARS + 1).endsWith("…");
        assertThat(v.text()).startsWith("昨天的行情回顾");
    }

    @Test
    @DisplayName("开全文时正文原样带出，工具出口一概不截断")
    void fullKeepsBody() {
        News n = news(LONG_BODY, null);

        assertThat(TestViews.factory().display(n).text()).isEqualTo(LONG_BODY);
        assertThat(TestViews.preview().full(n).text()).isEqualTo(LONG_BODY);
    }

    @Test
    @DisplayName("标签按完整正文判，不受展示截断影响")
    void boardUsesFullContent() {
        // 信号词在 60 字之后：只有拿全文判才会命中 A股
        String body = "本文为该栏目例行回顾，内容较长请耐心阅读，以下为正文部分内容。"
                + "内容较长，此处省略若干段落。".repeat(3)
                + "沪指收涨 1.2%，两市成交额放大。";
        News n = news(body, null);

        assertThat(TestViews.preview().display(n).text()).doesNotContain("沪指");
        assertThat(TestViews.preview().display(n).board()).isEqualTo(NewsBoard.A_SHARE);
    }

    @Test
    @DisplayName("结论里的 market 覆盖规则判定")
    void analysisOverridesBoard() {
        String analysis = """
                {"stocks":[{"market":"A股","name":"某标的"}]}""";
        // 标题命中海外词，但结论识别出 A 股标的
        News n = news("美联储主席鲍威尔：通胀回落仍不确定", analysis);

        assertThat(TestViews.factory().full(n).board()).isEqualTo(NewsBoard.A_SHARE);
    }

    @Test
    @DisplayName("存的结论 JSON 坏了当作没分析，状态仍照原样带出")
    void brokenAnalysisJsonIsNull() {
        NewsView v = TestViews.factory().display(news("标题", "{不是 JSON"));

        assertThat(v.analysis()).isNull();
        // 状态是存储层的事实，读模型不替它改判 —— 前端据此显示「已分析但无结论」
        assertThat(v.analysisStatus()).isEqualTo("pending");
    }

    @Test
    @DisplayName("个股与结论都解析成结构化字段，坏 JSON 退化成空列表")
    void stocksParsed() {
        News n = new News(7, "item-7", "标题", "正文", "https://example.com/7", 1_700_000_000L, "A",
                "[{\"name\":\"贵州茅台\",\"code\":\"600519\"}]", 0L, "done",
                "{\"sentiment\":\"bullish\"}", null, "deepseek-flash");
        NewsView v = TestViews.factory().display(n);

        assertThat(v.stocks()).containsExactly(java.util.Map.of("name", "贵州茅台", "code", "600519"));
        JsonNode analysis = v.analysis();
        assertThat(analysis.path("sentiment").asText()).isEqualTo("bullish");

        NewsView broken = TestViews.factory().display(new News(8, "item-8", "标题", "正文", null, 1L, "A",
                "not-json", 0L, "pending", "", null, null));
        assertThat(broken.stocks()).isEmpty();
        assertThat(broken.analysis()).isNull();
    }

    @Test
    @DisplayName("列表出口与单条出口拼出来的是同一个形状")
    void listMatchesSingle() {
        News n = news("沪指收涨", null);
        assertThat(TestViews.factory().display(List.of(n))).containsExactly(TestViews.factory().display(n));
    }

    private static News news(String content, String analysisJson) {
        return new News(1, "item-1", "", content, "https://example.com/1",
                1_700_000_000L, "A", "[]", 0L, "pending", analysisJson, null, null);
    }
}
