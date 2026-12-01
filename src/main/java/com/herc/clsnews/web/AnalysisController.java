package com.herc.clsnews.web;

import com.herc.clsnews.ai.AnalysisService;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import com.herc.clsnews.read.NewsView;
import com.herc.clsnews.read.NewsViewFactory;
import com.herc.clsnews.store.NewsStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 分析动作与它的状态轮询：点一下「分析」、批量查状态、失败重排。
 *
 * <p>三个路由是一组的，因为它们回答的都是「这条分析得怎么样了」。和 {@link NewsFeedController}
 * 分开的理由是依赖不同：那边只要 store + 读模型，这边要 {@code AnalysisService}（它背后是
 * 额度、认领、执行器、模型 key 四层）。混在一起时，页面加载信息流也要把分析服务整条链装配起来 ——
 * 测试里就得给每个列表用例准备模型实现。
 *
 * <p>控制器的职责边界：只做参数收敛与出口形状，配额、导流、认领、失败映射全在
 * {@link AnalysisService#analyzeNews}。所以这里没有 try/catch —— 异常由
 * {@link ApiExceptionHandler} 统一翻译。
 */
@RestController
@RequestMapping("/api")
public class AnalysisController {

    private final NewsStore store;
    private final AnalysisService analysis;
    private final NewsViewFactory views;
    private final AppProps props;

    public AnalysisController(NewsStore store, AnalysisService analysis, NewsViewFactory views, AppProps props) {
        this.store = store;
        this.analysis = analysis;
        this.views = views;
        this.props = props;
    }

    @PostMapping("/news/{id}/analyze")
    public ResponseEntity<?> analyze(@PathVariable long id,
                                     @RequestParam(defaultValue = "false") boolean force,
                                     HttpServletRequest req) {
        String role = Roles.of(req);
        AnalysisService.Outcome o = analysis.analyzeNews(id, force, role, Roles.capOf(role, props));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("item", views.display(o.item()));
        body.put("cached", o.cached());
        return ResponseEntity.ok(body);
    }

    /**
     * 前端轮询分析进度用。只回状态与结论，不回正文 —— 一条新闻的正文可能几千字，
     * 一次刷 20 条的进度不需要把它们全搬一遍。
     */
    @GetMapping("/analysis/state")
    public Map<String, Object> analysisState(@RequestParam String ids, HttpServletRequest req) {
        Map<String, Object> items = new LinkedHashMap<>();
        for (News n : store.findByIds(IdList.parse(ids))) {
            // 只取结论与状态，也照样走读模型：坏 JSON 当「没分析」的规则只有一处定义
            NewsView v = views.full(n);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("status", v.analysisStatus());
            m.put("analysis", v.analysis());
            items.put(String.valueOf(v.id()), m);
        }
        String role = Roles.of(req);
        String actor = Roles.quotaActor(role);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("analyzedToday", analysis.usedToday(actor));
        body.put("capped", analysis.capped(actor, Roles.capOf(role, props)));
        return body;
    }

    /** 把 failed 重排成可分析。提示语按当前模式给「接下来会发生什么」，而不是只说「成功」。 */
    @PostMapping("/analysis/retry-failed")
    public Map<String, Object> retryFailed() {
        int n = store.requeueFailed();
        boolean auto = props.getAnalysis().isAuto();
        return Map.of("requeued", n, "auto", auto,
                "hint", auto
                        ? "后台每 10 秒会取 3 条继续跑"
                        : "当前是手动模式，这些条目已重新变为可点击「分析」的状态");
    }
}
