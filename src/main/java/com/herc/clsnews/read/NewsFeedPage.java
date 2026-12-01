package com.herc.clsnews.read;

import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;

import java.util.List;

/**
 * 一页信息流：三种游标语义与各自的 {@code hasMore} 口径都在这里。
 *
 * <p>它从控制器里搬出来的原因不是「行数多」，而是这三段逻辑错了不会报错，只会安静地
 * 漏条目：空页时游标退回 0 会让客户端从头再拉一遍、翻历史时推进增量游标会把中间一大段
 * 判成「已看过」、首屏拿全局 max id 当游标等于替用户承认了没交付的那部分。
 * 这些规则值得脱离 HTTP 单独测（{@code NewsFeedPageTest}）。
 *
 * @param rows      本页数据，已按发布时间倒序
 * @param nextSince 增量游标：客户端下次带 {@code since} 拉新内容时用；0 表示不要推进
 * @param hasMore   是否还有更早/更新的内容，由各分支自己的口径算
 */
public record NewsFeedPage(List<News> rows, long nextSince, boolean hasMore) {

    /** 一页最多 200 条：参数越界在这里收口，别让下游的 LIMIT 去防。 */
    private static final int MAX_LIMIT = 200;

    /**
     * 按游标取一页。
     *
     * @param store     新闻存储
     * @param limit     期望条数，会被夹到 1..200
     * @param since     增量游标（大于 0 时优先）：取 id 比它新的
     * @param before    历史游标 id（since 为 0 时生效）
     * @param beforeTime 历史游标的发布时间，0 表示老客户端只给了 id
     */
    public static NewsFeedPage of(NewsStore store, int limit, long since, long before, long beforeTime) {
        int n = Math.max(1, Math.min(limit, MAX_LIMIT));

        if (since > 0) {
            List<News> rows = store.since(since, n);
            // 空页时游标原地不动：退回 since 而不是 0，否则「没有新条目」会被当成「从头开始」
            long nextSince = rows.isEmpty() ? since : rows.get(rows.size() - 1).id();
            // 按 hasMore 继续追是前端的责任，这里只如实回答「后面还有没有」
            return new NewsFeedPage(rows, nextSince, store.hasAfter(nextSince));
        }

        if (before > 0) {
            List<News> rows;
            boolean hasMore;
            // 游标是 (发布时间, id) 一对：只给 id 时会漏掉补采条目，见 NewsStore.before 上的说明。
            // beforeTime 缺省说明是老客户端，退回旧的「只按 id」行为，别直接当成 0 去比时间
            if (beforeTime > 0) {
                rows = store.before(beforeTime, before, n);
                hasMore = rows.size() >= n && store.countBefore(beforeTime, before) > rows.size();
            } else {
                rows = store.beforeById(before, n);
                hasMore = rows.size() >= n && store.countBeforeById(before) > rows.size();
            }
            // 翻历史不推进增量游标：这一页是更旧的内容，拿它当游标会把中间一大段判成「已看过」
            return new NewsFeedPage(rows, 0, hasMore);
        }

        List<News> rows = store.latest(n);
        // 首屏：本页最大 id 就是「已经给用户看过的最新位置」。
        // 不是全局最大 id —— 那等于替用户承认了没交付的那部分。
        long nextSince = rows.stream().mapToLong(News::id).max().orElse(0);
        return new NewsFeedPage(rows, nextSince, store.count() > rows.size());
    }
}
