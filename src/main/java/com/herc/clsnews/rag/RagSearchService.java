package com.herc.clsnews.rag;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.store.LikePattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class RagSearchService {

    // RRF 的经验常数：60 让两路的第 1 名和第 10 名差距不至于失控
    private static final int RRF_K = 60;

    private static final int SNIPPET_CHARS = 200;

    private static final int MAX_LIMIT = 20;

    public record Item(long id, String title, long publishTime, String snippet,
                       double score, Double vectorScore, Integer keywordRank, Integer vectorRank) {

        public Item(long id, String title, long publishTime, String snippet,
                    double score, Integer keywordRank, Integer vectorRank) {
            this(id, title, publishTime, snippet, score, null, keywordRank, vectorRank);
        }
    }

    /**
     * @param vectorTop 本路最高余弦相似度，0 表示没走向量分支。bge-m3 的绝对分数不可跨问题比较，
     *                  但同一问题内「最高分只有 0.5x」意味着这批基本都是语义噪声，调用方据此降口气
     */
    public record Result(List<Item> items, boolean degraded, String note, double vectorTop) {

        public Result(List<Item> items, boolean degraded, String note) {
            this(items, degraded, note, 0);
        }
    }

    private final AppProps.Rag cfg;
    private final NewsStore store;
    private final EmbeddingClient embedding;
    private final VectorSearch vectors;
    private final Clock clock;

    public RagSearchService(AppProps props, NewsStore store, EmbeddingClient embedding,
                            VectorSearch vectors, Clock clock) {
        this.cfg = props.getRag();
        this.store = store;
        this.embedding = embedding;
        this.vectors = vectors;
        this.clock = clock;
    }

    public Result search(String q, LocalDate from, LocalDate to, int limit, String mode) {
        String query = q == null ? "" : q.trim();
        if (query.isEmpty()) {
            return new Result(List.of(), false, "检索词为空");
        }
        query = query.length() > 50 ? query.substring(0, 50) : query;

        LocalDate toDate = to != null ? to : LocalDate.now(clock);
        LocalDate fromDate = from != null ? from : toDate.minusDays(Math.max(cfg.getDefaultDays(), 1) - 1L);
        if (fromDate.isAfter(toDate)) {
            return new Result(List.of(), false, "起始日期晚于结束日期");
        }
        long fromTs = fromDate.atStartOfDay(clock.getZone()).toEpochSecond();
        long toTs = toDate.plusDays(1).atStartOfDay(clock.getZone()).toEpochSecond();

        int cap = Math.max(1, Math.min(limit, MAX_LIMIT));
        int pool = Math.max(cfg.getTopK(), cap);

        boolean useKeyword = !"vector".equals(mode);
        boolean useVector = !"keyword".equals(mode);
        boolean degraded = false;
        String note = "";

        List<Long> keywordHits = List.of();
        List<VectorSearch.Hit> vectorHits = List.of();

        if (useKeyword) {
            keywordHits = store.searchIds(LikePattern.terms(query), fromTs, toTs, pool);
        }
        if (useVector) {
            if (!embedding.ready()) {
                degraded = useKeyword;
                note = useKeyword ? "embedding 未配置，已退回关键词检索" : "embedding 未配置，向量检索不可用";
            } else {
                try {
                    long start = System.currentTimeMillis();
                    float[] qv = embedding.embedQuery(query);
                    log.info("embedding rrt :" + (System.currentTimeMillis()-start) + "ms");

                    vectorHits = vectors.topK(qv, embedding.indexVersion(), fromTs, toTs, pool, cfg.getMinScore());
                } catch (Exception e) {
                    degraded = useKeyword;
                    note = useKeyword ? "向量检索失败，已退回关键词检索" : "向量检索失败，向量模式无结果";
                    log.warn("向量检索失败：{}", e.toString());
                }
            }
        }

        Map<Long, Integer> keywordRank = new HashMap<>();
        Map<Long, Integer> vectorRank = new HashMap<>();
        Map<Long, Double> score = new HashMap<>();
        // 原始余弦单独留一份：hybrid 的 score 是 RRF 融合分（量级 0.01x），
        // 调用方要判「够不够相关」只能看余弦，不能看融合分
        Map<Long, Double> cosine = new HashMap<>();

        for (int i = 0; i < keywordHits.size(); i++) {
            long id = keywordHits.get(i);
            keywordRank.put(id, i + 1);
            score.merge(id, 1.0 / (RRF_K + i + 1), Double::sum);
        }
        for (int i = 0; i < vectorHits.size(); i++) {
            VectorSearch.Hit hit = vectorHits.get(i);
            vectorRank.put(hit.newsId(), i + 1);
            cosine.put(hit.newsId(), hit.score());
            if (useVector && !useKeyword) {
                score.put(hit.newsId(), hit.score());
            } else {
                score.merge(hit.newsId(), 1.0 / (RRF_K + i + 1), Double::sum);
            }
        }
        if (keywordHits.isEmpty() && vectorHits.isEmpty()) {
            return new Result(List.of(), degraded, note.isEmpty() ? "该范围内没有找到相关电报" : note);
        }
        double vectorTop = vectorHits.isEmpty() ? 0 : vectorHits.get(0).score();

        List<Long> ordered = new ArrayList<>(new LinkedHashSet<>(score.keySet()));
        ordered.sort(Comparator.comparingDouble((Long id) -> score.getOrDefault(id, 0.0)).reversed());

        List<Long> picked = ordered.size() <= cap ? ordered : ordered.subList(0, cap);
        Map<Long, News> newsById = new HashMap<>();
        for (News n : store.findByIds(picked)) {
            newsById.put(n.id(), n);
        }

        List<Item> items = new ArrayList<>(picked.size());
        for (Long id : picked) {
            News n = newsById.get(id);
            if (n == null) {
                continue;
            }
            items.add(new Item(n.id(), n.title(), n.publishTime(), snippet(n.content()),
                    round(score.getOrDefault(id, 0.0)),
                    cosine.get(id) == null ? null : round(cosine.get(id)),
                    keywordRank.get(id), vectorRank.get(id)));
        }
        // 融合分相同时按发布时间倒序，避免同一件事的两条电报顺序随机
        items.sort(Comparator.comparingDouble(Item::score).reversed()
                .thenComparing(Comparator.comparingLong(Item::publishTime).reversed()));
        return new Result(items, degraded, note, vectorTop);
    }

    private static String snippet(String content) {
        if (content == null) {
            return "";
        }
        String flat = content.replace('\n', ' ').replace('\r', ' ').trim();
        return flat.length() <= SNIPPET_CHARS ? flat : flat.substring(0, SNIPPET_CHARS) + "…";
    }

    private static double round(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }
}
