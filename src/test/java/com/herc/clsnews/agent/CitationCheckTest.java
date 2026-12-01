package com.herc.clsnews.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 引用校验：留下什么、剥掉什么、以及「剥了几个」怎么数。
 *
 * <p>最后一件事最容易错：它只出现在一行日志和一个步骤条上，算错了没有任何报错会提醒。
 * 所以这里盯的不只是 refs，还有 {@code mentioned / stripped} 两个数。
 */
class CitationCheckTest {

    @Test
    @DisplayName("合法引用按出现顺序去重")
    void keepsValidRefsInOrder() {
        CitationCheck.Result r = CitationCheck.check(
                "英伟达有新动作 [[8]]，半导体也涨 [[5]] [[8]]",
                Set.of(5L, 8L));

        assertThat(r.refs()).containsExactly(8L, 5L);
        assertThat(r.mentioned()).isEqualTo(2);
        assertThat(r.stripped()).isZero();
    }

    @Test
    @DisplayName("白名单外的引用被剥掉，但正文里的标记不动")
    void stripsOutOfWhitelist() {
        CitationCheck.Result r = CitationCheck.check(
                "英伟达有新动作 [[5]]，还有编造 [[999]]",
                Set.of(5L));

        assertThat(r.refs()).containsExactly(5L);
        assertThat(r.mentioned()).isEqualTo(2);
        assertThat(r.stripped()).isEqualTo(1);
        // 标记留着：剥离是 refs 的事，渲染时前端按 refs 决定哪些可点
        assertThat(r.text()).contains("[[999]]");
    }

    @Test
    @DisplayName("写成 [[#12]] 也认，并统一成 [[12]]")
    void acceptsHashPrefixedRefs() {
        CitationCheck.Result r = CitationCheck.check(
                "降费措施 [[#12]] 与 [[13]]",
                Set.of(12L, 13L));

        assertThat(r.refs()).containsExactly(12L, 13L);
        assertThat(r.text()).doesNotContain("[[#12]]").contains("[[12]]");
    }

    @Test
    @DisplayName("[[#5]] 和 [[5]] 是同一个 id：只算一次，也不算被剥")
    void hashVariantIsSameId() {
        CitationCheck.Result r = CitationCheck.check("先看 [[#5]]，再看 [[5]]", Set.of(5L));

        assertThat(r.refs()).containsExactly(5L);
        assertThat(r.mentioned()).isEqualTo(1);
        assertThat(r.stripped()).isZero();
    }

    @Test
    @DisplayName("全部是幻影引用：refs 空、stripped 等于提到的个数")
    void allFabricated() {
        CitationCheck.Result r = CitationCheck.check("据说 [[901]] 和 [[902]] 都涨", Set.of(1L));

        assertThat(r.refs()).isEmpty();
        assertThat(r.mentioned()).isEqualTo(2);
        assertThat(r.stripped()).isEqualTo(2);
        assertThat(r.answer().empty()).isFalse();
    }

    @Test
    @DisplayName("超长数字的标记直接跳过，不把整次回答判成失败")
    void absurdlyLongIdIsIgnored() {
        CitationCheck.Result r = CitationCheck.check(
                "结论 [[123456789012345678901]] 与 [[7]]",
                Set.of(7L));

        assertThat(r.refs()).containsExactly(7L);
        assertThat(r.mentioned()).isEqualTo(1);
        assertThat(r.stripped()).isZero();
        // 无法解析的标记原样留在正文里，前端当普通文本
        assertThat(r.text()).contains("[[123456789012345678901]]");
    }

    @Test
    @DisplayName("空文本与 null：refs 空、计数为 0、blank")
    void emptyInputs() {
        CitationCheck.Result empty = CitationCheck.check("", Set.of(1L));
        assertThat(empty.refs()).isEmpty();
        assertThat(empty.answer().empty()).isTrue();

        CitationCheck.Result nil = CitationCheck.check(null, Set.of(1L));
        assertThat(nil.refs()).isEmpty();
        assertThat(nil.mentioned()).isZero();
        assertThat(nil.stripped()).isZero();
        assertThat(nil.answer().empty()).isTrue();
    }

    @Test
    @DisplayName("没有标记但有正文：不是空回答")
    void noMarks() {
        CitationCheck.Result r = CitationCheck.check("库里没有相关电报", Set.of(1L));

        assertThat(r.refs()).isEmpty();
        assertThat(r.answer().empty()).isFalse();
        assertThat(r.answer().empty()).isFalse();
    }

    @ParameterizedTest(name = "[{index}] {0} → mentioned {2}，stripped {3}")
    @DisplayName("mentioned / stripped 的口径：按「不同的 id」数，不按出现次数")
    @CsvSource({
            // 正文                  白名单   mentioned stripped
            "'[[1]] [[2]]',         '1,2',  2, 0",
            "'[[1]] [[9]]',         '1,2',  2, 1",
            "'[[3]]',               '1,2',  1, 1",
            "'没有引用',             '1,2',  0, 0",
            "'[[1]] [[1]] [[1]]',   '1',    1, 0",
    })
    void countsDistinctIds(String text, String allowedCsv, int mentioned, int stripped) {
        Set<Long> allowed = new LinkedHashSet<>();
        for (String s : allowedCsv.split(",")) {
            allowed.add(Long.valueOf(s.trim()));
        }

        CitationCheck.Result r = CitationCheck.check(text, allowed);

        assertThat(r.refs()).hasSize(mentioned - stripped);
        assertThat(r.mentioned()).isEqualTo(mentioned);
        assertThat(r.stripped()).isEqualTo(stripped);
    }
}
