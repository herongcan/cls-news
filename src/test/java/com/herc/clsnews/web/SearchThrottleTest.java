package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class SearchThrottleTest {

    private final AtomicLong clock = new AtomicLong(1_700_000_000_000L);
    private AppProps props;

    @BeforeEach
    void setUp() {
        props = new AppProps();
        props.getRag().setSearchPerMinute(3);
        props.getRag().setSearchGlobalPerMinute(0);
    }

    private SearchThrottle throttle() {
        return new SearchThrottle(props, clock::get);
    }

    @Test
    @DisplayName("额度内放行，用完即拒并给出剩余秒数")
    void allowsThenDenies() {
        SearchThrottle t = throttle();
        for (int i = 0; i < 3; i++) {
            assertThat(t.acquire("alice", "1.1.1.1").allowed()).as("第 %d 次仍在额度内", i + 1).isTrue();
        }
        SearchThrottle.Decision d = t.acquire("alice", "1.1.1.1");
        assertThat(d.allowed()).isFalse();
        assertThat(d.retryAfterSec()).isBetween(1L, 60L)
                .as("Retry-After 必须大于 0，否则前端会立刻重试再撞一次");
    }

    @Test
    @DisplayName("过了整分钟自动重置：不需要人工解锁")
    void resetsNextMinute() {
        SearchThrottle t = throttle();
        for (int i = 0; i < 3; i++) t.acquire("alice", "1.1.1.1");
        assertThat(t.acquire("alice", "1.1.1.1").allowed()).isFalse();

        clock.addAndGet(60_000);
        assertThat(t.acquire("alice", "1.1.1.1").allowed()).isTrue();
    }

    @Test
    @DisplayName("额度按账号隔离，同 IP 的不同账号互不牵连")
    void isolatedPerUser() {
        SearchThrottle t = throttle();
        for (int i = 0; i < 3; i++) t.acquire("alice", "1.1.1.1");
        assertThat(t.acquire("alice", "1.1.1.1").allowed()).isFalse();
        assertThat(t.acquire("bob", "1.1.1.1").allowed())
                .as("一个人刷爆额度不该连坐另一个账号").isTrue();
    }

    @Test
    @DisplayName("没有账号时退回按 IP 计数：否则不带身份就是免限流通道")
    void fallsBackToIp() {
        SearchThrottle t = throttle();
        for (int i = 0; i < 3; i++) t.acquire("", "1.1.1.1");
        assertThat(t.acquire("", "1.1.1.1").allowed()).isFalse();
        assertThat(t.acquire("", "2.2.2.2").allowed()).isTrue();
    }

    @Test
    @DisplayName("全局额度对所有账号生效")
    void globalCapAppliesToEveryone() {
        props.getRag().setSearchPerMinute(0);
        props.getRag().setSearchGlobalPerMinute(2);
        SearchThrottle t = throttle();

        assertThat(t.acquire("alice", "1.1.1.1").allowed()).isTrue();
        assertThat(t.acquire("bob", "2.2.2.2").allowed()).isTrue();
        assertThat(t.acquire("carol", "3.3.3.3").allowed()).isFalse();
    }

    @Test
    @DisplayName("被个人额度拒掉的请求不占全局那一格")
    void deniedRequestDoesNotConsumeGlobal() {
        props.getRag().setSearchPerMinute(1);
        props.getRag().setSearchGlobalPerMinute(2);
        SearchThrottle t = throttle();

        assertThat(t.acquire("alice", "1.1.1.1").allowed()).isTrue();
        assertThat(t.acquire("alice", "1.1.1.1").allowed()).isFalse();
        assertThat(t.acquire("alice", "1.1.1.1").allowed()).isFalse();
        assertThat(t.acquire("bob", "2.2.2.2").allowed())
                .as("全局还有一格，不能因为 alice 超限被提前吃掉").isTrue();
    }

    @Test
    @DisplayName("两个额度都配 0 表示完全不限")
    void zeroMeansUnlimited() {
        props.getRag().setSearchPerMinute(0);
        props.getRag().setSearchGlobalPerMinute(0);
        SearchThrottle t = throttle();
        for (int i = 0; i < 100; i++) {
            assertThat(t.acquire("alice", "1.1.1.1").allowed()).isTrue();
        }
        assertThat(t.size()).as("不限次时不该留任何计数记录").isZero();
    }

    @Test
    @DisplayName("上一分钟的窗口会被清掉，不会随账号数无限涨")
    void staleWindowsAreSwept() {
        SearchThrottle t = throttle();
        for (int i = 0; i < 20; i++) {
            t.acquire("u" + i, "1.1.1.1");
            clock.addAndGet(1000);
        }
        assertThat(t.size()).isEqualTo(20);

        clock.addAndGet(120_000);
        t.acquire("late", "9.9.9.9");
        assertThat(t.size()).as("超过清理间隔后，旧窗口只剩当前这一条").isEqualTo(1);
    }
}
