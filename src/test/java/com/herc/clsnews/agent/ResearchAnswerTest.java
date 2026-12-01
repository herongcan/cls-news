package com.herc.clsnews.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ResearchAnswerTest {

    @Test
    @DisplayName("提取合法引用，去重按出现顺序")
    void extractsValidRefs() {
        ResearchAnswer a = ResearchAnswer.extract(
                "英伟达有新动作 [[5]]，半导体也涨 [[5]] [[8]]",
                Set.of(5L, 8L));
        assertThat(a.refs()).containsExactly(5L, 8L);
    }

    @Test
    @DisplayName("白名单外的引用被剥掉")
    void stripsOutOfWhitelist() {
        ResearchAnswer a = ResearchAnswer.extract(
                "英伟达有新动作 [[5]]，还有编造 [[999]]",
                Set.of(5L));
        assertThat(a.refs()).containsExactly(5L);
    }

    @Test
    @DisplayName("写成 [[#12]] 也认，并统一成 [[12]]")
    void acceptsHashPrefixedRefs() {
        ResearchAnswer a = ResearchAnswer.extract(
                "降费措施 [[#12]] 与 [[13]]",
                Set.of(12L, 13L));
        assertThat(a.refs()).containsExactly(12L, 13L);
        assertThat(a.text()).doesNotContain("[[#12]]").contains("[[12]]");
    }

    @Test
    @DisplayName("正文原样保留，含被剥掉的标记")
    void keepsRawText() {
        ResearchAnswer a = ResearchAnswer.extract(
                "英伟达 [[5]] 编造 [[999]]",
                Set.of(5L));
        assertThat(a.text()).contains("[[999]]");
    }

    @Test
    @DisplayName("空文本返回空 refs 且 empty")
    void emptyText() {
        ResearchAnswer a = ResearchAnswer.extract("", Set.of(1L));
        assertThat(a.refs()).isEmpty();
        assertThat(a.empty()).isTrue();
    }

    @Test
    @DisplayName("无引用标记")
    void noMarks() {
        ResearchAnswer a = ResearchAnswer.extract("库里没有相关电报", Set.of(1L));
        assertThat(a.refs()).isEmpty();
        assertThat(a.empty()).isFalse();
    }
}
