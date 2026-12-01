package com.herc.clsnews.agent;

import java.util.List;

/**
 * 一次回答的产物：正文 + 有效引用。
 *
 * <p>它就是落库与接口的形状（{@code {"text": "...", "refs": [1, 2]}}），所以只放数据。
 * 「哪些引用能留下」是过程，在 {@link CitationCheck} 里 —— 两者分开后，
 * 这个 record 不会因为校验规则变化而改动，前端拿到的字段也不会跟着漂。
 */
public record ResearchAnswer(String text, List<Long> refs) {

    public ResearchAnswer {
        refs = refs == null ? List.of() : List.copyOf(refs);
    }

    public boolean empty() {
        return text == null || text.isBlank();
    }
}
