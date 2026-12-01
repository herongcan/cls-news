package com.herc.clsnews.web;

import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class LikePatternTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private NewsStore store;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
    }

    private List<String> titles(String keyword) {
        return store.search(LikePattern.terms(keyword), Long.MAX_VALUE, Long.MAX_VALUE, 50)
                .stream().map(News::title).toList();
    }

    @Test
    @DisplayName("百分号被转义，不再当通配符")
    void escapesPercent() {
        assertThat(LikePattern.of("100%")).isEqualTo("%100\\%%");
    }

    @Test
    @DisplayName("下划线被转义，不再匹配任意单字符")
    void escapesUnderscore() {
        assertThat(LikePattern.of("a_b")).isEqualTo("%a\\_b%");
    }

    @Test
    @DisplayName("反斜杠先转，不能被二次转义")
    void escapesBackslashFirst() {
        // 输入 c:\x  →  c:\\x  （SQL 侧配合 ESCAPE '\' 还原成字面反斜杠）
        assertThat(LikePattern.of("c:\\x")).isEqualTo("%c:\\\\x%");
        // 输入 %\_  →  三个字符各自转义，顺序错了这里就会多出反斜杠
        assertThat(LikePattern.of("%\\_")).isEqualTo("%\\%\\\\\\_%");
    }

    @Test
    @DisplayName("普通中文两字词原样包上 %，不做多余处理")
    void plainKeywordUntouched() {
        assertThat(LikePattern.of("涨停")).isEqualTo("%涨停%");
        assertThat(LikePattern.of("")).isEqualTo("%%");
        assertThat(LikePattern.of(null)).isEqualTo("%%");
    }

    @Test
    @DisplayName("搜 100% 只命中真带百分号的标题，不命中 100元")
    void searchWithPercentIsPrecise() {
        TestDb.insert(jdbc, "a", "公司利润增长100%（公告）", "正文", 100);
        TestDb.insert(jdbc, "b", "公司利润增长100元", "正文", 101);

        assertThat(titles("100%")).containsExactly("公司利润增长100%（公告）");
        assertThat(titles("100")).as("不带通配符时两条都该命中").hasSize(2);
    }

    @Test
    @DisplayName("搜 a_b 不会命中 axb")
    void searchWithUnderscoreIsPrecise() {
        TestDb.insert(jdbc, "a", "代号 a_b 的产品", "正文", 100);
        TestDb.insert(jdbc, "b", "代号 axb 的产品", "正文", 101);

        assertThat(titles("a_b")).containsExactly("代号 a_b 的产品");
    }

    @Test
    @DisplayName("正文命中也算，且翻页游标不重复")
    void searchMatchesContentAndPages() {
        for (int i = 1; i <= 5; i++) {
            TestDb.insert(jdbc, "n" + i, "标题" + i, "正文都提到回购", 1000 + i);
        }
        List<News> first = store.search(LikePattern.terms("回购"), Long.MAX_VALUE, Long.MAX_VALUE, 2);
        assertThat(first).hasSize(2);
        News tail = first.get(first.size() - 1);
        List<News> second = store.search(LikePattern.terms("回购"),
                tail.publishTime(), tail.id(), 2);
        assertThat(second).hasSize(2);
        assertThat(second).extracting(News::id).doesNotContainAnyElementsOf(
                first.stream().map(News::id).toList());
        assertThat(store.countSearch(LikePattern.terms("回购"))).isEqualTo(5);
    }

    @Test
    @DisplayName("按空白切词，多个词之间是 AND")
    void multiTermRequiresAllWords() {
        TestDb.insert(jdbc, "a", "英伟达发布新芯片", "股价盘前暴跌", 100);
        TestDb.insert(jdbc, "b", "英伟达发布新芯片", "股价盘前上涨", 101);
        TestDb.insert(jdbc, "c", "AMD 发布新芯片", "股价盘前暴跌", 102);

        assertThat(titles("英伟达 暴跌")).containsExactly("英伟达发布新芯片");
        assertThat(store.countSearch(LikePattern.terms("英伟达 暴跌"))).isEqualTo(1);
    }

    @Test
    @DisplayName("分词：首尾与重复空白不影响，空串与 null 是空列表，最多 8 个词")
    void splitByWhitespace() {
        assertThat(LikePattern.terms("英伟达 暴跌")).containsExactly("%英伟达%", "%暴跌%");
        assertThat(LikePattern.terms("  英伟达   暴跌 ")).containsExactly("%英伟达%", "%暴跌%");
        assertThat(LikePattern.terms("")).isEmpty();
        assertThat(LikePattern.terms(null)).isEmpty();
        assertThat(LikePattern.terms("a b c d e f g h i j")).hasSize(8);
    }

    @Test
    @DisplayName("搜索结果里补采条目（id 大、发布时间早）也不会被翻页跳过")
    void searchPagingKeepsLateIngest() {
        for (int i = 1; i <= 4; i++) {
            TestDb.insert(jdbc, "n" + i, "回购" + i, "正文", 1000 + i);
        }
        // 最后采集到，但发布时间比第 2 条还早：只拿 id 当游标时这条会被整段跳过
        TestDb.insert(jdbc, "late", "回购迟到", "正文", 1001);

        Set<Long> seen = new HashSet<>();
        long time = Long.MAX_VALUE;
        long id = Long.MAX_VALUE;
        for (int guard = 0; guard < 10; guard++) {
            List<News> page = store.search(LikePattern.terms("回购"), time, id, 2);
            if (page.isEmpty()) {
                break;
            }
            page.forEach(n -> seen.add(n.id()));
            News tail = page.get(page.size() - 1);
            time = tail.publishTime();
            id = tail.id();
            if (page.size() < 2) {
                break;
            }
        }
        assertThat(seen).hasSize(5);
    }
}
