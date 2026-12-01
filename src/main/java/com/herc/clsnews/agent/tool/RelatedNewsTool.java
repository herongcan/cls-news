package com.herc.clsnews.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.store.NewsStore;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 语义检索。
 *
 * <p>开关直接落在 Bean 上：{@code app.rag.search-enabled=false} 时这个类压根不存在，
 * schema 少一项、执行也调不到 —— 不必再在方法体里写「未开启」的分支，
 * 也就不会出现「schema 里有、提示词里有、实际不给用」这种三处不同步的状态。
 */
@Component
@Order(50)
@ConditionalOnProperty(prefix = "app.rag", name = "search-enabled", havingValue = "true", matchIfMissing = true)
public class RelatedNewsTool implements NewsTool {

    static final int DEFAULT_LIMIT = 5;

    static final int MAX_LIMIT = 10;

    // 低于这个余弦相似度就认为整批都是弱候选：实测正确命中的最高分最低 0.62，无关题最高 0.60
    static final double WEAK_VECTOR = 0.60;

    private final NewsStore store;

    private final RagSearchService rag;

    private final NewsToolRenderer renderer;

    public RelatedNewsTool(NewsStore store, RagSearchService rag, NewsToolRenderer renderer) {
        this.store = store;
        this.rag = rag;
        this.renderer = renderer;
    }

    @Tool(name = "find_related_news",
            description = "语义检索：用一句自然语言描述要找的内容，同时做关键词与语义召回。"
                    + "用于「某个生意 / 趋势怎么样」这类说不出确切关键词的问题。"
                    + "查具体公司名、代码、公告原文请用 search_news。")
    public String related(
            @ToolParam(description = "自然语言描述，如「数据中心高功耗服务器的散热生意」") String query,
            @ToolParam(description = "起始日期 yyyy-MM-dd，缺省为最近 " + AppProps.Rag.DEFAULT_DAYS + " 天",
                    required = false) String from,
            @ToolParam(description = "结束日期 yyyy-MM-dd，缺省今天", required = false) String to,
            @ToolParam(description = "条数，默认 " + DEFAULT_LIMIT + "，上限 " + MAX_LIMIT,
                    required = false) Integer limit,
            ToolContext ctx) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            throw new IllegalStateException("query 不能为空");
        }
        int n = limit == null ? DEFAULT_LIMIT : Math.max(1, Math.min(limit, MAX_LIMIT));
        LocalDate fromDate = dateArg("from", from);
        LocalDate toDate = dateArg("to", to);

        RagSearchService.Result result = rag.search(q, fromDate, toDate, n, "hybrid");
        if (result.items().isEmpty()) {
            return result.note().isBlank() ? "没有找到相关电报。" : "没有找到相关电报：" + result.note();
        }

        // 按检索给出的顺序回查正文：RRF 名次只在 Result 里，findByIds 不保证顺序
        Map<Long, News> byId = new HashMap<>();
        for (News news : store.findByIds(result.items().stream().map(RagSearchService.Item::id).toList())) {
            byId.put(news.id(), news);
        }
        List<News> ordered = result.items().stream()
                .map(it -> byId.get(it.id()))
                .filter(java.util.Objects::nonNull)
                .toList();
        if (ordered.isEmpty()) {
            return "没有找到相关电报。";
        }
        Citations.add(ctx, ordered.stream().map(News::id).toList());

        String head = "语义检索「" + q + "」命中 " + ordered.size() + " 条"
                + (result.degraded() ? "（" + result.note() + "）" : "");
        // bge-m3 的绝对分数分不开相关与无关（实测无关题也能到 0.60），只能提示模型别把弱候选当证据
        double top = result.vectorTop();
        if (top > 0 && top < WEAK_VECTOR) {
            head += "\n注意：最高相似度只有 " + String.format(Locale.ROOT, "%.2f", top)
                    + "，以下条目只是语义相近、未确认与问题相关；材料不足就直接说库里没有依据。";
        }
        return head + "\n\n" + renderer.many(ordered);
    }

    @Override
    public String stepHint(JsonNode args) {
        String q = args == null ? "" : args.path("query").asText("");
        return "语义「" + q + "」";
    }

    /**
     * 语义检索是唯一需要单独立规矩的工具：既要说明「什么时候用它而不是 search_news」，
     * 又要提醒「有返回 ≠ 有依据」。这两条放回主模板会变成对不存在工具的引用，
     * 所以由工具自己带着 —— 关掉检索时这段文字随 Bean 一起消失。
     */
    @Override
    public String promptSection() {
        return """
                7. 还有一个工具 find_related_news：用一句自然语言描述要找的内容，按语义召回。
                   说不出确切关键词（「那个给服务器散热的生意」）时用它；查公司名、代码仍用 search_news。
                8. 「有没有材料」看的是相关性，不是「检索有没有结果」。检索几乎总会有返回，
                   若那些电报虽然字面相近、却并不回答这个问题（find_related_news 还会写明
                   「只是语义相近、未确认与问题相关」），就当没有依据，直接说「库里没有相关的电报」，
                   不要挑几条相近的凑成答案。""";
    }

    /** 语义检索要走向量库与检索服务，只读 HTTP 白名单里没有等价路径。 */
    @Override
    public boolean httpExposed() {
        return false;
    }

    /** 严格解析：日期打错时让模型自己改，不静默当成今天（静默会让它以为查过了）。 */
    private static LocalDate dateArg(String key, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalStateException(key + " 需为 yyyy-MM-dd，收到：" + raw);
        }
    }
}
