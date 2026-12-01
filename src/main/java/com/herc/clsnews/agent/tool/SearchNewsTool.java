package com.herc.clsnews.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.herc.clsnews.model.News;
import com.herc.clsnews.store.LikePattern;
import com.herc.clsnews.store.NewsStore;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 关键词检索。注意 q 用默认的 required=true：模型必须给关键词，
 * 否则它会拿「最新几条」来凑一个「搜过了」的答案。
 *
 * <p>本条工具只暴露 before(id) 一个游标：Agent 一次最多取 8 条，翻页极少，
 * 不值得为它加第二个必填参数（beforeTime=0 时 store 内部退回只按 id 过滤）。
 */
@Component
@Order(20)
public class SearchNewsTool implements NewsTool {

    static final int DEFAULT_LIMIT = 8;

    static final int MAX_LIMIT = 30;

    static final int MAX_QUERY = 50;

    private final NewsStore store;

    private final NewsToolRenderer renderer;

    public SearchNewsTool(NewsStore store, NewsToolRenderer renderer) {
        this.store = store;
        this.renderer = renderer;
    }

    @Tool(name = "search_news",
            description = "按关键词搜索历史电报（匹配标题和正文）。查某个公司、板块、事件的历次提及。")
    public String search(
            @ToolParam(description = "关键词，如「半导体」「降准」") String q,
            @ToolParam(description = "条数，默认 " + DEFAULT_LIMIT + "，上限 " + MAX_LIMIT,
                    required = false) Integer limit,
            @ToolParam(description = "游标：上一页返回的 nextBefore，用于翻下一页",
                    required = false) Long before,
            ToolContext ctx) {
        String kw = q == null ? "" : q.trim();
        // 空白关键词不要静默变成「全表 LIKE」：那样「搜索」退化成「列表」，
        // 模型还会以为自己搜到了东西
        if (kw.isEmpty()) {
            throw new IllegalStateException("q 不能为空");
        }
        if (kw.length() > MAX_QUERY) {
            kw = kw.substring(0, MAX_QUERY);
        }
        int n = limit == null ? DEFAULT_LIMIT : Math.max(1, Math.min(limit, MAX_LIMIT));
        long cursor = before == null || before <= 0 ? Long.MAX_VALUE : before;

        List<String> terms = LikePattern.terms(kw);
        List<News> items = store.search(terms, 0, cursor, n);
        if (items.isEmpty()) {
            return "没有匹配「" + kw + "」的电报。";
        }
        Citations.add(ctx, items.stream().map(News::id).toList());

        long total = store.countSearch(terms);
        boolean hasMore = items.size() == n && total > items.size();
        String head = "匹配「" + kw + "」共 " + total + " 条，本页 " + items.size() + " 条"
                + (hasMore ? "，还有更多（下一次传 before=" + items.get(items.size() - 1).id() + "）" : "，已到底");
        return head + "\n\n" + renderer.many(items);
    }

    @Override
    public String stepHint(JsonNode args) {
        String q = args == null ? "" : args.path("q").asText("");
        return "搜「" + q + "」";
    }
}
