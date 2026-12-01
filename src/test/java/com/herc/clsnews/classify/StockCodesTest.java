package com.herc.clsnews.classify;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 个股代码归一化的边界。这些规则以前夹在 400 行的分析器里，一行测试都没有 ——
 * 模型编代码、市场写错、占位词混进来，全靠线上肉眼发现。
 */
class StockCodesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    @DisplayName("市场判定：模型自报的市场词优先，代码前缀是自证")
    void marketFromWordsAndPrefix() {
        assertThat(StockCodes.marketOf("港股", "")).isEqualTo(StockCodes.HK);
        assertThat(StockCodes.marketOf("香港主板", "")).isEqualTo(StockCodes.HK);
        assertThat(StockCodes.marketOf("us", "")).isEqualTo(StockCodes.US);
        assertThat(StockCodes.marketOf("纳斯达克", "")).isEmpty();
        // 「纳斯达克」不在词表里，只能靠代码前缀；没代码就判不出来
        assertThat(StockCodes.marketOf("美股", "")).isEqualTo(StockCodes.US);
        assertThat(StockCodes.marketOf("A股", "")).isEqualTo(StockCodes.A_SHARE);
        assertThat(StockCodes.marketOf("", "sz300502")).isEqualTo(StockCodes.A_SHARE);
        assertThat(StockCodes.marketOf("", "BJ430047")).isEqualTo(StockCodes.A_SHARE);
        assertThat(StockCodes.marketOf("", "hk00700")).isEqualTo(StockCodes.HK);
        assertThat(StockCodes.marketOf("", "AAPL")).isEmpty();
        assertThat(StockCodes.marketOf(null, null)).isEmpty();
    }

    @Test
    @DisplayName("A 股代码必须带 sh/sz/bj 前缀，纯数字不当成 A 股")
    void canonicalAShare() {
        assertThat(StockCodes.canonical(StockCodes.A_SHARE, "sh600362")).isEqualTo("sh600362");
        assertThat(StockCodes.canonical(StockCodes.A_SHARE, "SZ300502")).isEqualTo("sz300502");
        assertThat(StockCodes.canonical(StockCodes.A_SHARE, "600362")).isEmpty();
        assertThat(StockCodes.canonical(StockCodes.A_SHARE, "hk00700")).isEmpty();
    }

    @Test
    @DisplayName("港股：hk 前缀原样，纯 4~5 位数字补 hk")
    void canonicalHk() {
        assertThat(StockCodes.canonical(StockCodes.HK, "hk00700")).isEqualTo("hk00700");
        assertThat(StockCodes.canonical(StockCodes.HK, "00700")).isEqualTo("hk00700");
        assertThat(StockCodes.canonical(StockCodes.HK, "9988")).isEqualTo("hk9988");
        assertThat(StockCodes.canonical(StockCodes.HK, "sh600362")).isEmpty();
    }

    @Test
    @DisplayName("美股：大写 ticker，去掉模型自加的 US 前缀")
    void canonicalUs() {
        assertThat(StockCodes.canonical(StockCodes.US, "aapl")).isEqualTo("AAPL");
        assertThat(StockCodes.canonical(StockCodes.US, "usAAPL")).isEqualTo("AAPL");
        assertThat(StockCodes.canonical(StockCodes.US, "BRK.B")).isEqualTo("BRK.B");
        assertThat(StockCodes.canonical(StockCodes.US, "sh600362")).isEmpty();
    }

    @Test
    @DisplayName("市场未知：只认能自证的 A 股/港股，纯字母不猜美股")
    void canonicalWhenMarketUnknown() {
        assertThat(StockCodes.canonical("", "sh600362")).isEqualTo("sh600362");
        assertThat(StockCodes.canonical("", "hk00700")).isEqualTo("hk00700");
        assertThat(StockCodes.canonical("", "00700")).isEqualTo("hk00700");
        // 模型随手写的「OX」不能被当成真 ticker 存进库
        assertThat(StockCodes.canonical("", "OX")).isEmpty();
        assertThat(StockCodes.canonical(null, "sh600362")).isEqualTo("sh600362");
    }

    @Test
    @DisplayName("占位词和空值一律丢弃")
    void noiseIsDropped() {
        for (String noise : new String[]{"未标注", "未标", "未知", "无", "-", "null", "  "}) {
            assertThat(StockCodes.canonical(StockCodes.A_SHARE, noise)).isEmpty();
        }
        assertThat(StockCodes.canonical(StockCodes.A_SHARE, null)).isEmpty();
        assertThat(StockCodes.canonical(StockCodes.A_SHARE, "600362.SH")).isEmpty();
    }

    @Test
    @DisplayName("原文 stock_list 建名称索引：缺名称或代码的项跳过")
    void byNameFromSourceList() throws Exception {
        Map<String, String> map = StockCodes.byName(MAPPER.readTree("""
                [{"name":"新易盛","code":"sz300502"},
                 {"name":"只有名字"},
                 {"code":"sz000001"},
                 {"name":"","code":"sz000002"}]
                """));
        assertThat(map).containsExactly(Map.entry("新易盛", "sz300502"));

        assertThat(StockCodes.byName(null)).isEmpty();
        assertThat(StockCodes.byName(MAPPER.readTree("{}"))).isEmpty();
    }
}
