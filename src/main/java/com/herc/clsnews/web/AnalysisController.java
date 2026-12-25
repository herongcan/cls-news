package com.herc.clsnews.web;

import com.herc.clsnews.ai.AnalysisService;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.error.ApiException;
import com.herc.clsnews.model.News;
import com.herc.clsnews.read.NewsView;
import com.herc.clsnews.read.NewsViewFactory;
import com.herc.clsnews.store.NewsStore;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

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
@Slf4j
public class AnalysisController {

    private final NewsStore store;
    private final AnalysisService analysis;
    private final NewsViewFactory views;
    private final AppProps props;
    private final AgentStreams streams;

    public AnalysisController(NewsStore store, AnalysisService analysis, NewsViewFactory views,
                              AppProps props, AgentStreams streams) {
        this.store = store;
        this.analysis = analysis;
        this.views = views;
        this.props = props;
        this.streams = streams;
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
     * 流式分析：事件顺序为 open →（若干）delta → done，失败时以 error 收尾。
     *
     * <p>开流前的拒绝（404/400/429/409/503）仍走普通 JSON 错误体 —— 此时还没开始推流，
     * 前端按 HTTP 状态处理；开流之后模型失败只能发 error 事件（响应已经固定 200）。
     */
    @PostMapping("/news/{id}/analyze/stream")
    public Object analyzeStream(@PathVariable long id,
                                @RequestParam(defaultValue = "false") boolean force,
                                HttpServletRequest req) {
        String role = Roles.of(req);
        AnalysisService.Outcome prepared =
                analysis.prepareAnalyze(id, force, role, Roles.capOf(role, props));

        // 比单次模型调用宽一点：读完流后还要解析、落库、推 done
        SseEmitter emitter = new SseEmitter(props.getAnalysis().getTimeoutMs() + 10_000L);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onTimeout(() -> {
            closed.set(true);
            emitter.complete();
        });
        emitter.onError(t -> closed.set(true));
        emitter.onCompletion(() -> closed.set(true));

        ScheduledFuture<?> beat = streams.ping(
                () -> AgentStreams.push(emitter, closed, SseEmitter.event().comment("ping")));

        Runnable task = () -> {
            try {
                AgentStreams.push(emitter, closed, SseEmitter.event().name("open")
                        .data(Map.of("at", System.currentTimeMillis()), MediaType.APPLICATION_JSON));
                if (prepared.cached()) {
                    AgentStreams.push(emitter, closed, doneEvent(prepared.item(), true));
                    return;
                }
                News done = analysis.finishAnalyze(prepared.item(), role, chunk ->
                        AgentStreams.push(emitter, closed, SseEmitter.event().name("delta")
                                .data(Map.of("t", chunk), MediaType.APPLICATION_JSON)));
                AgentStreams.push(emitter, closed, doneEvent(done, false));
            } catch (ApiException e) {
                log.info("分析流式中止 id={} code={}：{}", id, e.code(), e.getMessage());
                AgentStreams.push(emitter, closed, errorEvent(e.code(), e.getMessage()));
            } catch (Exception e) {
                log.warn("分析流式异常 id={}：{}", id, e.getMessage());
                AgentStreams.push(emitter, closed, errorEvent("MODEL_ERROR", "模型返回异常，稍后再试"));
            } finally {
                beat.cancel(false);
                closed.set(true);
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                    // 连接已断
                }
            }
        };
        try {
            streams.submit(task);
        } catch (RejectedExecutionException e) {
            beat.cancel(false);
            closed.set(true);
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 连接已断
            }
            if (!prepared.cached()) {
                analysis.abortClaim(prepared.item());
            }
            log.warn("分析流式线程池已满，拒绝一个请求 id={}", id);
            throw new ApiException(429, "BUSY", "同时进行的分析太多，稍后再试");
        }
        return emitter;
    }

    private SseEmitter.SseEventBuilder doneEvent(News item, boolean cached) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("item", views.display(item));
        body.put("cached", cached);
        return SseEmitter.event().name("done").data(body, MediaType.APPLICATION_JSON);
    }

    private static SseEmitter.SseEventBuilder errorEvent(String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("error", message == null ? "分析失败" : message);
        return SseEmitter.event().name("error").data(body, MediaType.APPLICATION_JSON);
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
