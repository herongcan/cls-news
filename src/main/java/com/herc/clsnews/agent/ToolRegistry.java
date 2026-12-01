package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.web.LikePattern;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
public class ToolRegistry {

    static final int MAX_CHARS = 8000;

    static final int TEXT_CHARS = 600;

    static final int DEFAULT_LIMIT = 8;

    static final int MAX_LIMIT = 30;

    static final int DEFAULT_RELATED_LIMIT = 5;

    static final int MAX_RELATED_LIMIT = 10;

    // 低于这个余弦相似度就认为整批都是弱候选：实测正确命中的最高分最低 0.62，无关题最高 0.60
    static final double WEAK_VECTOR = 0.60;

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZONE);

    private final NewsStore store;
    private final ObjectMapper mapper;
    private final RagSearchService rag;
    private final AppProps.Rag ragCfg;

    public ToolRegistry(NewsStore store, ObjectMapper mapper, RagSearchService rag, AppProps props) {
        this.store = store;
        this.mapper = mapper;
        this.rag = rag;
        this.ragCfg = props.getRag();
    }

    public JsonNode toolsSchema() {
        ArrayNode arr = mapper.createArrayNode();
        arr.add(fn("latest_news", "取财联社最新电报（按发布时间倒序）。用于回答「最近有什么消息 / 今天有什么大事」。",
                schema(new Prop("limit", "integer", "条数，默认 " + DEFAULT_LIMIT + "，上限 " + MAX_LIMIT)),
                List.of()));
        arr.add(fn("search_news", "按关键词搜索历史电报（匹配标题和正文）。查某个公司、板块、事件的历次提及。",
                schema(new Prop("q", "string", "关键词，如「半导体」「降准」"),
                        new Prop("limit", "integer", "条数，默认 " + DEFAULT_LIMIT),
                        new Prop("before", "integer", "游标：上一页返回的 nextBefore，用于翻下一页")),
                List.of("q")));
        arr.add(fn("get_news", "按 id 取单条电报的完整正文与已有分析结论。",
                schema(new Prop("id", "integer", "新闻 id，如 1312")),
                List.of("id")));
        arr.add(fn("news_stats", "采集与分析状态：总条数、待分析积压、已分析数。回答「数据新不新 / 积压多少」时用。",
                schema(),
                List.of()));
        // 开关决定工具数，工具数会改变上游请求体（tools 数组），关掉时行为与接 RAG 前完全一致
        if (ragCfg.isSearchEnabled()) {
            arr.add(fn("find_related_news",
                    "语义检索：用一句自然语言描述要找的内容，同时做关键词与语义召回。"
                            + "用于「某个生意 / 趋势怎么样」这类说不出确切关键词的问题。"
                            + "查具体公司名、代码、公告原文请用 search_news。",
                    schema(new Prop("query", "string", "自然语言描述，如「数据中心高功耗服务器的散热生意」"),
                            new Prop("from", "string", "起始日期 yyyy-MM-dd，缺省为最近 "
                                    + ragCfg.getDefaultDays() + " 天"),
                            new Prop("to", "string", "结束日期 yyyy-MM-dd，缺省今天"),
                            new Prop("limit", "integer", "条数，默认 " + DEFAULT_RELATED_LIMIT
                                    + "，上限 " + MAX_RELATED_LIMIT)),
                    List.of("query")));
        }
        return arr;
    }

    public String execute(String name, String argumentsJson) {
        JsonNode args;
        try {
            args = mapper.readTree(argumentsJson == null || argumentsJson.isBlank() ? "{}" : argumentsJson);
        } catch (Exception e) {
            throw new IllegalStateException("工具参数不是合法 JSON：" + argumentsJson, e);
        }
        return switch (name) {
            case "latest_news" -> latestNews(args);
            case "search_news" -> searchNews(args);
            case "get_news" -> getNews(args);
            case "news_stats" -> newsStats();
            case "find_related_news" -> findRelatedNews(args);
            default -> throw new IllegalStateException("未知工具：" + name);
        };
    }

    // ---------------------------------------------------------------- 工具实现

    private String latestNews(JsonNode args) {
        int limit = clampInt(args, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        List<News> items = store.latest(limit);
        if (items.isEmpty()) {
            return "库里还没有电报。";
        }
        return joinNews(items);
    }

    private String searchNews(JsonNode args) {
        String q = text(args, "q");
        if (q.isEmpty()) {
            throw new IllegalStateException("q 不能为空");
        }
        if (q.length() > 50) {
            q = q.substring(0, 50);
        }
        int limit = clampInt(args, "limit", DEFAULT_LIMIT, 1, MAX_LIMIT);
        long before = longArg(args, "before", Long.MAX_VALUE);
        List<String> terms = LikePattern.terms(q);
        // 工具侧只暴露 before(id) 一个游标：beforeTime 传 0 就退回「只按 id 过滤」，
        // 与旧行为一致。Agent 一次最多取 5 条，翻页极少，不值得为它加第二个必填参数
        List<News> items = store.search(terms, 0, before, limit);
        if (items.isEmpty()) {
            return "没有匹配「" + q + "」的电报。";
        }
        long total = store.countSearch(terms);
        boolean hasMore = items.size() == limit && total > items.size();
        String head = "匹配「" + q + "」共 " + total + " 条，本页 " + items.size() + " 条"
                + (hasMore ? "，还有更多（下一次传 before=" + items.get(items.size() - 1).id() + "）" : "，已到底");
        return head + "\n\n" + joinNews(items);
    }

    private String getNews(JsonNode args) {
        long id = longArg(args, "id", 0L);
        if (id <= 0) {
            throw new IllegalStateException("id 必须是正整数");
        }
        return store.findById(id)
                .map(n -> clip(fmtNews(n, true)))
                .orElse("没有 id=" + id + " 的电报。");
    }

    private String newsStats() {
        long total = store.count();
        long pending = store.countByStatus("pending");
        long analyzed = store.countByStatus("done");
        long failed = store.countByStatus("failed");
        long maxId = store.maxId();
        return "新闻总数: " + total + "   待分析: " + pending + "   已分析: " + analyzed
                + "   失败: " + failed + "\n最新 id: " + maxId;
    }

    private String findRelatedNews(JsonNode args) {
        if (!ragCfg.isSearchEnabled()) {
            throw new IllegalStateException("语义检索未开启，请用 search_news");
        }
        String q = text(args, "query");
        if (q.isEmpty()) {
            throw new IllegalStateException("query 不能为空");
        }
        int limit = clampInt(args, "limit", DEFAULT_RELATED_LIMIT, 1, MAX_RELATED_LIMIT);
        LocalDate from = dateArg(args, "from");
        LocalDate to = dateArg(args, "to");

        RagSearchService.Result result = rag.search(q, from, to, limit, "hybrid");
        if (result.items().isEmpty()) {
            return result.note().isBlank() ? "没有找到相关电报。" : "没有找到相关电报：" + result.note();
        }

        // 按检索给出的顺序回查正文：RRF 名次只在 Result 里，findByIds 不保证顺序
        Map<Long, News> byId = new HashMap<>();
        for (News n : store.findByIds(result.items().stream().map(RagSearchService.Item::id).toList())) {
            byId.put(n.id(), n);
        }
        List<News> ordered = result.items().stream()
                .map(it -> byId.get(it.id()))
                .filter(Objects::nonNull)
                .toList();
        String head = "语义检索「" + q + "」命中 " + ordered.size() + " 条"
                + (result.degraded() ? "（" + result.note() + "）" : "");
        // bge-m3 的绝对分数分不开相关与无关（实测无关题也能到 0.60），只能提示模型别把弱候选当证据
        double top = result.vectorTop();
        if (top > 0 && top < WEAK_VECTOR) {
            head += "\n注意：最高相似度只有 " + String.format(java.util.Locale.ROOT, "%.2f", top)
                    + "，以下条目只是语义相近、未确认与问题相关；材料不足就直接说库里没有依据。";
        }
        return head + "\n\n" + joinNews(ordered);
    }

    private static LocalDate dateArg(JsonNode args, String key) {
        String raw = text(args, key);
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException e) {
            throw new IllegalStateException(key + " 需为 yyyy-MM-dd，收到：" + raw);
        }
    }

    // ---------------------------------------------------------------- 渲染

    private String fmtNews(News n, boolean withAnalysis) {
        List<String> lines = new ArrayList<>();
        lines.add("#" + n.id() + "  " + ts(n.publishTime()) + "  [" + nvl(n.level()) + "] "
                + nvl(n.title(), "(无标题)"));
        String body = nvl(n.content());
        lines.add(body.length() > TEXT_CHARS ? body.substring(0, TEXT_CHARS) + "…" : body);
        lines.add("分析: " + nvl(n.analysisStatus()));
        if (withAnalysis && n.analysisJson() != null && !n.analysisJson().isBlank()) {
            lines.add("结论: " + n.analysisJson());
        }
        return String.join("\n", lines);
    }

    private String joinNews(List<News> items) {
        StringBuilder out = new StringBuilder();
        for (News n : items) {
            String s = fmtNews(n, false);
            if (out.length() > 0 && out.length() + s.length() + 2 > MAX_CHARS) {
                out.append("\n\n[已省略后续条目：单次返回有字符上限，缩小 limit 或用 before 翻页]");
                break;
            }
            if (out.length() > 0) {
                out.append("\n\n");
            }
            out.append(s);
        }
        return out.toString();
    }

    private String clip(String s) {
        return s.length() <= MAX_CHARS ? s : s.substring(0, MAX_CHARS) + "\n\n[已截断，共 " + s.length() + " 字符]";
    }

    private static String ts(long epoch) {
        if (epoch <= 0) {
            return "-";
        }
        return TIME_FMT.format(Instant.ofEpochSecond(epoch));
    }

    // ---------------------------------------------------------------- schema 构造

    private JsonNode fn(String name, String description, JsonNode params, List<String> required) {
        ObjectNode f = mapper.createObjectNode();
        // OpenAI function-calling 的标准格式：type + function{name, description, parameters}
        f.put("type", "function");
        ObjectNode fn = f.putObject("function");
        fn.put("name", name);
        fn.put("description", description);
        // required 写进 parameters（OpenAI function calling 的标准位置），
        // 让模型知道哪些参数非给不可。不写的话它可能漏传 q，工具侧再兜一次才报「q 不能为空」
        if (!required.isEmpty()) {
            ArrayNode req = ((ObjectNode) params).putArray("required");
            for (String r : required) {
                req.add(r);
            }
        }
        fn.set("parameters", params);
        return f;
    }

    private JsonNode schema(Prop... props) {
        ObjectNode s = mapper.createObjectNode();
        s.put("type", "object");
        ObjectNode properties = s.putObject("properties");
        for (Prop p : props) {
            ObjectNode pn = properties.putObject(p.name());
            pn.put("type", p.type());
            if (p.description() != null) {
                pn.put("description", p.description());
            }
        }
        s.put("additionalProperties", false);
        return s;
    }

    // ---------------------------------------------------------------- 参数解析

    private static int clampInt(JsonNode args, String key, int def, int min, int max) {
        JsonNode n = args == null ? null : args.get(key);
        if (n == null || !n.isNumber()) {
            return def;
        }
        return Math.max(min, Math.min(n.asInt(def), max));
    }

    private static long longArg(JsonNode args, String key, long def) {
        JsonNode n = args == null ? null : args.get(key);
        if (n == null || !n.isNumber()) {
            return def;
        }
        return n.asLong(def);
    }

    private static String text(JsonNode args, String key) {
        JsonNode n = args == null ? null : args.get(key);
        if (n == null || n.isNull()) {
            return "";
        }
        return n.asText("").trim();
    }

    private static String nvl(String s) {
        return s == null || s.isBlank() ? "-" : s;
    }

    private static String nvl(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }

    private record Prop(String name, String type, String description) {
    }
}
