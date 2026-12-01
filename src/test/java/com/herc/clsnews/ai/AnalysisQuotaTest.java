package com.herc.clsnews.ai;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.error.ApiException;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 额度口径：一本账、两个维度（全站 / 个人）、一条时区边界。
 *
 * <p>这些用例以前是围绕 {@code AnalysisService} 写的 —— 要测「还能不能点」得先把整个分析服务
 * 拼起来（假分析器、ObjectMapper、Clock）。拆出 {@link AnalysisQuota} 之后直接测账本本身。
 */
class AnalysisQuotaTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private NewsStore store;
    private AppProps props;
    private AnalysisQuota quota;
    private long newsId;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
        newsId = TestDb.insert(jdbc, "a", 100);

        props = new AppProps();
        props.getSecurity().setGuestDailyCap(10);
        props.getAnalysis().setDailyCap(300);
        quota = new AnalysisQuota(store, props, TestClock.cst());
    }

    private void calls(int n, String actor) {
        for (int i = 0; i < n; i++) {
            store.recordCall(newsId, actor);
        }
    }

    @Test
    @DisplayName("游客额度：第 10 次用完封顶，主账号不受影响")
    void guestCapIsPerRole() {
        calls(9, "guest");
        assertThat(quota.capped("guest", 10)).as("9 次时还能点").isFalse();

        calls(1, "guest");
        assertThat(quota.capped("guest", 10)).as("第 10 次之后就封顶").isTrue();
        assertThat(quota.capped("rw", null))
                .as("游客的额度不该把主账号一起封了 —— 那是两笔预算")
                .isFalse();
    }

    @Test
    @DisplayName("全站上限对所有人生效，包括没有独立额度的主账号")
    void globalCapAppliesToEveryone() {
        props.getAnalysis().setDailyCap(3);
        calls(3, "guest");

        assertThat(quota.capped("rw", null)).as("游客花掉的也是真钱，全站上限要算进来").isTrue();
        assertThat(quota.capped("guest", 10)).isTrue();
    }

    @Test
    @DisplayName("计数按 actor 分开：guest 用的不算到 rw 头上")
    void actorCountsAreSeparate() {
        calls(3, "guest");
        calls(1, "rw");

        assertThat(quota.usedToday("guest")).isEqualTo(3);
        assertThat(quota.usedToday("rw")).isEqualTo(1);
        assertThat(quota.usedToday()).as("无 actor = 全站总数").isEqualTo(4);
    }

    @Test
    @DisplayName("昨天（跨自然日）的调用不计入今天")
    void yesterdayDoesNotCount() {
        long startOfToday = LocalDate.now(TestClock.CST).atStartOfDay(TestClock.CST).toEpochSecond();
        jdbc.update("INSERT INTO analysis_call (ts, news_id, actor) VALUES (?,?,?)",
                startOfToday - 60, newsId, "guest");

        assertThat(quota.usedToday()).isZero();
        assertThat(quota.capped("guest", 10)).isFalse();
    }

    @Test
    @DisplayName("日切跟业务时区走：北京时间 0 点换天，不随服务器时区漂")
    void dayBoundaryFollowsBusinessZone() {
        // 钉在北京时间 2026-12-01 00:30（UTC 还是 11-30 16:30）。
        // 若这里仍用 systemDefault，跑在 UTC 的机器上会把「今天」算成 UTC 的 12-01，
        // 两条记录会被一起算进去，这条断言就会红。
        long beijingMidnight = java.time.Instant.parse("2026-11-30T16:00:00Z").getEpochSecond();
        AnalysisQuota fixed = new AnalysisQuota(store, props, TestClock.at("2026-11-30T16:30:00Z"));

        jdbc.update("INSERT INTO analysis_call (ts, news_id, actor) VALUES (?,?,?)",
                beijingMidnight - 60, newsId, "guest");        // 北京 11-30 23:59 —— 昨天
        jdbc.update("INSERT INTO analysis_call (ts, news_id, actor) VALUES (?,?,?)",
                beijingMidnight + 600, newsId, "guest");       // 北京 12-01 00:10 —— 今天

        assertThat(fixed.usedToday()).as("只数北京时间的今天").isEqualTo(1);
    }

    @Test
    @DisplayName("超额度的 429 文案要点明是哪个上限：全站 vs 游客")
    void requireNamesTheCapThatWasHit() {
        props.getAnalysis().setDailyCap(2);
        calls(2, "guest");

        assertThatThrownBy(() -> quota.require("rw", null))
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.status()).isEqualTo(429);
                    assertThat(e.code()).isEqualTo("CAPPED");
                    assertThat(e.getMessage()).contains("今日分析已达上限 2 条");
                });

        // 全站没满、个人满了：说的是游客那份额度，不能写成「已达上限 300 条」让人以为系统坏了
        props.getAnalysis().setDailyCap(300);
        calls(8, "guest");
        assertThatThrownBy(() -> quota.require("guest", 10))
                .isInstanceOfSatisfying(ApiException.class, e ->
                        assertThat(e.getMessage()).contains("游客账号今日 10 次"));
    }

    @Test
    @DisplayName("没超额时 require 不抛，也不动账本")
    void requirePassesWhenUnderCap() {
        calls(1, "guest");
        quota.require("guest", 10);
        assertThat(quota.usedToday("guest")).as("check 本身不该记账").isEqualTo(1);
    }
}
