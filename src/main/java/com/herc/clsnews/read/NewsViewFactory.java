package com.herc.clsnews.read;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.classify.NewsBoard;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 把存储行 {@link News} 拼成读模型 {@link NewsView} —— 全项目唯一一处拼装。
 *
 * <p>这里解决的都是「读的时候才发现」的问题，而不是字段搬运：
 * <ul>
 *   <li>结论 JSON 解析失败当作没分析（坏一行不能拖垮整页）</li>
 *   <li>标签用<b>完整正文</b>判，不用截断后的展示文本 —— 否则同一条新闻在开/关全文模式时标签会不一样</li>
 *   <li>标签在规则判定之上再按结论里的 {@code stocks[].market} 覆盖（规则说海外、但模型识别出 A 股标的最可信）</li>
 * </ul>
 */
@Component
public class NewsViewFactory {

    /** 关掉全文时正文保留的字数。超出部分只留省略号，够列表页看出「这条讲什么」。 */
    static final int PREVIEW_CHARS = 60;

    private final ObjectMapper mapper;
    private final AppProps props;

    public NewsViewFactory(ObjectMapper mapper, AppProps props) {
        this.mapper = mapper;
        this.props = props;
    }

    /**
     * 展示出口：尊重 {@code app.display.fulltext}，关掉时正文截到 {@link #PREVIEW_CHARS} 字。
     *
     * <p>截断只发生在读模型这一层，存储与分析始终用全文。
     */
    public NewsView display(News n) {
        return build(n, !props.getDisplay().isFulltext());
    }

    public List<NewsView> display(List<News> rows) {
        return rows.stream().map(this::display).toList();
    }

    /**
     * 非展示出口（工具、内部接口）：正文完整。
     *
     * <p>提示词能承受的字数由各渲染器的字符预算决定（{@code NewsToolRenderer} 是 600 字/条），
     * 不能借用「列表页截 60 字」那个策略 —— 模型拿半句话会答得比不答更糟。
     */
    public NewsView full(News n) {
        return build(n, false);
    }

    public List<NewsView> full(List<News> rows) {
        return rows.stream().map(this::full).toList();
    }

    private NewsView build(News n, boolean preview) {
        JsonNode analysis = analysis(n.analysisJson());

        String text = n.content() == null ? "" : n.content();
        if (preview && text.length() > PREVIEW_CHARS) {
            text = text.substring(0, PREVIEW_CHARS) + "…";
        }

        String board = NewsBoard.overlay(NewsBoard.of(n.title(), n.content()), markets(analysis));

        return new NewsView(n.id(), n.publishTime(), n.level(), n.title(), text,
                n.url(), stocks(n.stocksJson()), analysis, n.analysisStatus(), board);
    }

    private JsonNode analysis(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            // 存进去的 JSON 坏了就当作没分析，别让列表整个 500
            return null;
        }
    }

    private static List<String> markets(JsonNode analysis) {
        if (analysis == null) {
            return List.of();
        }
        JsonNode arr = analysis.get("stocks");
        if (arr == null || !arr.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode s : arr) {
            String m = s.path("market").asText("");
            if (!m.isBlank()) {
                out.add(m);
            }
        }
        return out;
    }

    private List<Map<String, String>> stocks(String json) {
        if (json == null || json.isBlank() || "[]".equals(json)) {
            return List.of();
        }
        try {
            return mapper.readValue(json, mapper.getTypeFactory()
                    .constructCollectionType(List.class,
                            mapper.getTypeFactory().constructMapType(Map.class, String.class, String.class)));
        } catch (Exception e) {
            return List.of();
        }
    }
}
