package com.herc.clsnews.web;

import com.herc.clsnews.error.ApiException;
import com.herc.clsnews.model.News;
import com.herc.clsnews.read.NewsFeedPage;
import com.herc.clsnews.read.NewsView;
import com.herc.clsnews.read.NewsViewFactory;
import com.herc.clsnews.store.LikePattern;
import com.herc.clsnews.store.NewsStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 信息流：列表、搜索、单条。
 *
 * <p>从 {@code NewsController} 拆出来的是「读新闻」这一件事；分析动作在
 * {@link AnalysisController}，状态快照在 {@link StatusController}，访问日志在
 * {@link VisitController}。拆之前四件事共用一份依赖清单（采集任务、来源装配、分析服务、
 * 访问日志…），任何一个路由想改参数都要先看那 9 个字段里哪个才相关。
 *
 * <p>游标语义不在这里：三种游标各自的 {@code hasMore} 口径在 {@link NewsFeedPage}，
 * 它比控制器更需要被单独测。
 */
@RestController
@RequestMapping("/api")
public class NewsFeedController {

    private final NewsStore store;
    private final NewsViewFactory views;
    private final StatusReport status;
    private final Clock clock;

    public NewsFeedController(NewsStore store, NewsViewFactory views, StatusReport status, Clock clock) {
        this.store = store;
        this.views = views;
        this.status = status;
        this.clock = clock;
    }

    @GetMapping("/news")
    public Map<String, Object> news(@RequestParam(defaultValue = "10") int limit,
                                    @RequestParam(defaultValue = "0") long since,
                                    @RequestParam(defaultValue = "0") long before,
                                    @RequestParam(defaultValue = "0") long beforeTime,
                                    HttpServletRequest req) {
        NewsFeedPage page = NewsFeedPage.of(store, limit, since, before, beforeTime);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", views.display(page.rows()));
        body.put("nextSince", page.nextSince());
        body.put("hasMore", page.hasMore());
        // 保留字段：老前端拿它当游标，去掉会让还没刷新的页面直接不增量
        body.put("maxId", store.maxId());
        body.put("serverTime", clock.instant().getEpochSecond());
        body.put("stats", status.forRole(Roles.of(req)));
        return body;
    }

    @GetMapping("/news/search")
    public Map<String, Object> search(@RequestParam(name = "q", required = false) String q,
                                      @RequestParam(defaultValue = "10") int limit,
                                      @RequestParam(defaultValue = "0") long before,
                                      @RequestParam(defaultValue = "0") long beforeTime) {
        int n = Math.max(1, Math.min(limit, 200));
        String kw = q == null ? "" : q.trim();
        if (kw.length() > 50) {
            kw = kw.substring(0, 50);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        // 空关键词不查库：LIKE '%%' 会命中全表，「搜索」就退化成了「列表」，
        // 而且前端会显示「找到 441 条」这种毫无意义的提示。
        if (kw.isEmpty()) {
            body.put("items", List.of());
            body.put("total", 0);
            body.put("hasMore", false);
            body.put("maxId", store.maxId());
            body.put("serverTime", clock.instant().getEpochSecond());
            return body;
        }

        List<String> terms = LikePattern.terms(kw);
        long cursor = before > 0 ? before : Long.MAX_VALUE;
        // beforeTime 原样传给 store：0 表示老客户端，store 内部退回只按 id 过滤
        List<News> rows = store.search(terms, beforeTime, cursor, n);

        body.put("items", views.display(rows));
        body.put("total", store.countSearch(terms));
        // 取满一页就认为可能还有：最后一页刚好取满时会多发一次请求拿到空数组，
        // 用一次多余的往返换「不必预先 count 每页剩余」，在 400 条量级上划算。
        body.put("hasMore", rows.size() >= n);
        body.put("maxId", store.maxId());
        body.put("serverTime", clock.instant().getEpochSecond());
        return body;
    }

    @GetMapping("/news/{id}")
    public ResponseEntity<?> one(@PathVariable long id) {
        return store.findById(id)
                .<ResponseEntity<?>>map(n -> ResponseEntity.ok(views.display(n)))
                .orElseThrow(() -> new ApiException(404, "NOT_FOUND", "id 不存在：" + id));
    }
}
