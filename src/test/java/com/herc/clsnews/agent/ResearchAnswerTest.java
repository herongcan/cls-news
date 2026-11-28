package com.herc.clsnews.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * research 答案的引用提取与白名单过滤。
 *
 * <p>核心是「引用必须可核对」：模型引用的 {@code [[id]]} 只能来自工具真的返回过的
 * 白名单，编造的 id 被剥掉，但正文里的标记原样保留（用户能看到它引了东西，只是不可点）。
 */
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
