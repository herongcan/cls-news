package com.herc.clsnews.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 最新电报。四个工具里最常被调用的一个，所以排在最前面（@Order 决定 schema 顺序，
 * 顺序变了模型看到的工具列表就变了，属于对模型可见的变更）。
 */
@Component
@Order(10)
public class LatestNewsTool implements NewsTool {

    static final int DEFAULT_LIMIT = 8;

    static final int MAX_LIMIT = 30;

    private final NewsStore store;

    private final NewsToolRenderer renderer;

    public LatestNewsTool(NewsStore store, NewsToolRenderer renderer) {
        this.store = store;
        this.renderer = renderer;
    }

    @Tool(name = "latest_news",
            description = "取财联社最新电报（按发布时间倒序）。用于回答「最近有什么消息 / 今天有什么大事」。")
    public String latest(
            @ToolParam(description = "条数，默认 " + DEFAULT_LIMIT + "，上限 " + MAX_LIMIT,
                    required = false) Integer limit,
            ToolContext ctx) {
        int n = clamp(limit);
        List<News> items = store.latest(n);
        if (items.isEmpty()) {
            return "库里还没有电报。";
        }
        Citations.add(ctx, items.stream().map(News::id).toList());
        return renderer.many(items);
    }

    @Override
    public String stepHint(JsonNode args) {
        return "最新 " + clamp(intOrNull(args, "limit")) + " 条";
    }

    private static int clamp(Integer v) {
        return v == null ? DEFAULT_LIMIT : Math.max(1, Math.min(v, MAX_LIMIT));
    }

    private static Integer intOrNull(JsonNode args, String key) {
        if (args == null) {
            return null;
        }
        JsonNode n = args.get(key);
        return n != null && n.isNumber() ? n.asInt() : null;
    }
}
