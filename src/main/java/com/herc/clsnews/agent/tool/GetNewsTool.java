package com.herc.clsnews.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.herc.clsnews.store.NewsStore;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 读单条全文。追问「那第二条呢」时用它把原文捞出来 ——
 * 模型手里只有编号，正文必须由工具提供，否则它会靠记忆编。
 */
@Component
@Order(30)
public class GetNewsTool implements NewsTool {

    private final NewsStore store;

    private final NewsToolRenderer renderer;

    public GetNewsTool(NewsStore store, NewsToolRenderer renderer) {
        this.store = store;
        this.renderer = renderer;
    }

    @Tool(name = "get_news",
            description = "按 id 取单条电报的完整正文与已有分析结论。")
    public String get(
            @ToolParam(description = "新闻 id，如 1312") Long id,
            ToolContext ctx) {
        if (id == null || id <= 0) {
            throw new IllegalStateException("id 必须是正整数");
        }
        var n = store.findById(id).orElse(null);
        if (n == null) {
            return "没有 id=" + id + " 的电报。";
        }
        Citations.add(ctx, java.util.List.of(id));
        return renderer.clip(renderer.one(n, true));
    }

    @Override
    public String stepHint(JsonNode args) {
        return args == null ? "原文" : "取 #" + args.path("id").asText("-");
    }
}
