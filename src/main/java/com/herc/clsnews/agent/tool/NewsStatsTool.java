package com.herc.clsnews.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.herc.clsnews.store.NewsStore;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 采集与分析状态。回答「数据新不新 / 积压多少」时用，
 * 也是模型判断「库里到底有没有东西」的唯一依据 —— 没有它，
 * 空库时模型会开始编造。
 */
@Component
@Order(40)
public class NewsStatsTool implements NewsTool {

    private final NewsStore store;

    public NewsStatsTool(NewsStore store) {
        this.store = store;
    }

    @Tool(name = "news_stats",
            description = "采集与分析状态：总条数、待分析积压、已分析数。回答「数据新不新 / 积压多少」时用。")
    public String stats() {
        long total = store.count();
        long pending = store.countByStatus("pending");
        long analyzed = store.countByStatus("done");
        long failed = store.countByStatus("failed");
        long maxId = store.maxId();
        return "新闻总数: " + total + "   待分析: " + pending + "   已分析: " + analyzed
                + "   失败: " + failed + "\n最新 id: " + maxId;
    }

    @Override
    public String stepHint(JsonNode args) {
        return "汇总";
    }
}
