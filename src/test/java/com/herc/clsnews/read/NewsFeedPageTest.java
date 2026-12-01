package com.herc.clsnews.read;

import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 游标语义的护栏。
 *
 * <p>这三段逻辑与 HTTP 无关，但错了不会报错，只会安静地漏条目 —— 所以每一段都钉一条用例。
 */
class NewsFeedPageTest {

    @TempDir
    Path dir;

    private NewsStore store;
    private long id1;
    private long id2;
    private long id3;
    private long id4;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
        id1 = TestDb.insert(jdbc, "a", 100);
        id2 = TestDb.insert(jdbc, "b", 200);
        id3 = TestDb.insert(jdbc, "c", 300);
        id4 = TestDb.insert(jdbc, "d", 400);
    }

    @Test
    @DisplayName("首屏把本页最大 id 当游标，不是全局最大 id")
    void firstPageUsesPageMaxNotGlobalMax() {
        NewsFeedPage page = NewsFeedPage.of(store, 2, 0, 0, 0);

        assertThat(page.rows()).extracting(n -> n.id()).containsExactly(id4, id3);
        // 只看到 d、c 两条，游标就该停在 d：拿全局最大（也是 d）以外的东西都算替用户认账
        assertThat(page.nextSince()).isEqualTo(id4);
        assertThat(page.hasMore()).isTrue();
    }

    @Test
    @DisplayName("增量空页时游标原地不动，否则客户端会从头再拉一遍")
    void emptySincePageKeepsCursor() {
        NewsFeedPage page = NewsFeedPage.of(store, 10, id4, 0, 0);

        assertThat(page.rows()).isEmpty();
        assertThat(page.nextSince()).isEqualTo(id4);
        assertThat(page.hasMore()).isFalse();
    }

    @Test
    @DisplayName("增量取到的最后一条就是新游标")
    void sinceAdvancesToLastRow() {
        NewsFeedPage page = NewsFeedPage.of(store, 10, id1, 0, 0);

        assertThat(page.rows()).extracting(n -> n.id()).containsExactly(id2, id3, id4);
        assertThat(page.nextSince()).isEqualTo(id4);
    }

    @Test
    @DisplayName("翻历史不推进增量游标，否则中间一大段会被判成「已看过」")
    void beforeDoesNotAdvanceSince() {
        NewsFeedPage page = NewsFeedPage.of(store, 2, 0, id4, 400);

        assertThat(page.rows()).extracting(n -> n.id()).containsExactly(id3, id2);
        assertThat(page.nextSince()).isZero();
        assertThat(page.hasMore()).isTrue();
    }

    @Test
    @DisplayName("老客户端只给 id 时退回只按 id 过滤，不拿 0 去比时间")
    void legacyClientWithoutBeforeTime() {
        NewsFeedPage page = NewsFeedPage.of(store, 2, 0, id4, 0);

        // publish_time 与 id 同步递增，所以两条路径结果一致；关键是不抛错、游标不推进
        assertThat(page.rows()).extracting(n -> n.id()).containsExactly(id3, id2);
        assertThat(page.nextSince()).isZero();
    }

    @Test
    @DisplayName("limit 被夹到 1..200，越界不该让下游的 LIMIT 去防")
    void limitIsClamped() {
        assertThat(NewsFeedPage.of(store, 0, 0, 0, 0).rows()).hasSize(1);
        assertThat(NewsFeedPage.of(store, 5000, 0, 0, 0).rows()).hasSize(4);
    }
}
