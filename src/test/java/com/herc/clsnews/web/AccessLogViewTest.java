package com.herc.clsnews.web;

import com.herc.clsnews.store.AccessLogStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 访问日志两种出口的一致性。
 *
 * <p>CSV 的转义是这里唯一「错得很难看」的地方：UA 里带逗号、引号是常态，
 * 漏一个就让整行错位到下一列，用 Excel 对账的人不会报错，只会算错。
 */
class AccessLogViewTest {

    private static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    private static AccessLogStore.LogRow row(String ua) {
        return new AccessLogStore.LogRow(7, 1700000000L, "1.2.3.4", "vid-1", "Mac",
                "macOS 15", "Chrome 130", "/", "https://cls.cn", ua);
    }

    @Test
    @DisplayName("CSV 表头是 JSON 键序去掉 ts：人读的表里不需要再放一份原始时间戳")
    void csvHeaderMatchesJsonKeys() {
        Map<String, Object> json = AccessLogView.row(row("UA"), CST);
        String header = AccessLogView.csv(List.of(row("UA")), CST).lines().findFirst().orElseThrow();

        assertThat(header.split(","))
                .containsExactlyElementsOf(json.keySet().stream().filter(k -> !"ts".equals(k)).toList());
    }

    @Test
    @DisplayName("时间按业务时区渲染，同一份数据在东八区不该显示 UTC 钟点")
    void timeFollowsZone() {
        assertThat(AccessLogView.row(row("UA"), CST).get("time")).isEqualTo("2023-11-15 06:13:20");
        assertThat(AccessLogView.row(row("UA"), ZoneId.of("UTC")).get("time"))
                .isEqualTo("2023-11-14 22:13:20");
    }

    @Test
    @DisplayName("CSV 里的引号翻倍：UA 带引号很常见，漏转义会整行错列")
    void quotesAreDoubled() {
        String csv = AccessLogView.csv(List.of(row("Mozilla/5.0 \"Chrome\", x")), CST);

        assertThat(csv).contains("\"Mozilla/5.0 \"\"Chrome\"\", x\"");
        // 字段数没被逗号撑开：10 列 + 行尾
        assertThat(csv.lines().count()).isEqualTo(2);
    }

    @Test
    @DisplayName("空值输出空串而不是字符串 null")
    void nullBecomesEmpty() {
        AccessLogStore.LogRow r = new AccessLogStore.LogRow(1, 0, null, null, null, null, null, null, null, null);

        assertThat(AccessLogView.csv(List.of(r), CST)).doesNotContain("null");
        assertThat(AccessLogView.row(r, CST).get("ua")).isNull();
    }
}
