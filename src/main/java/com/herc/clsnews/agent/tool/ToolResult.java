package com.herc.clsnews.agent.tool;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 一次工具调用的结果，分三份用途不同的数据：
 *
 * @param text      回灌给模型的文本。它本身就是 prompt 的一部分，改一个空格都可能改变模型行为
 * @param citedIds  本次结果里真实出现过的新闻 id。引用白名单用它，不再靠正则扫文本
 *                  —— 新工具只要漏写一个 "#"，正则扫描就会把合法引用当成幻觉剥掉
 * @param stepHint  步骤条上给人看的一句话（"搜「英伟达」"），不是原始 JSON
 */
public record ToolResult(String text, Set<Long> citedIds, String stepHint) {

    public ToolResult {
        text = text == null ? "" : text;
        citedIds = citedIds == null || citedIds.isEmpty()
                ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(citedIds));
        stepHint = stepHint == null ? "" : stepHint;
    }

    public static ToolResult of(String text) {
        return new ToolResult(text, Set.of(), "");
    }
}
