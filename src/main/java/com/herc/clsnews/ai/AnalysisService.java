package com.herc.clsnews.ai;

import com.herc.clsnews.classify.TitleRules;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.error.ApiException;
import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;
import org.springframework.stereotype.Service;

import java.util.function.Consumer;

/**
 * 手动分析链路：一个人点了「分析」之后发生的事。
 *
 * <p>顺序本身就是规则，每一步都写在 {@link #analyzeNews} 里，且各有各的理由：
 * 功能开关 → 模型就绪 → 找到这条 → 刚分析过就给缓存 → 导流内容拒绝 → 配额 → 原子认领 →
 * 执行 → 回读最新行。
 *
 * <p>它不再负责三件事，各自有归属：
 * <ul>
 *   <li>额度口径 —— {@link AnalysisQuota}；</li>
 *   <li>记账/调用/落库 —— {@link AnalysisRunner}（与后台链路共用同一段）；</li>
 *   <li>启动期把卡住的 analyzing 捡回来、清理旧记账 —— {@code job.AnalysisHousekeeping}。</li>
 * </ul>
 * 拆开之前这些都在一个类里：构造函数有副作用（每 new 一次就动一次库），{@code analyzeNews} 有 60 行，
 * 而「后台分析」那条链路又把这四步重抄了一遍。
 *
 * <p>对页面而言它仍是「分析的状态与动作」的入口（{@code enabled}/{@code ready}/{@code modelName}/
 * {@code usage}/{@code usedToday}），所以控制器不必知道额度与执行器是两个对象。
 */
@Service
public class AnalysisService {

    /** 结论的新鲜期：这段时间内重复点击直接给缓存，不重复烧钱。 */
    private static final long FRESH_SECONDS = 90;

    private final NewsStore store;
    private final Analyzer analyzer;
    private final AppProps props;
    private final AnalysisQuota quota;
    private final AnalysisRunner runner;

    public AnalysisService(NewsStore store, Analyzers analyzers, AppProps props,
                           AnalysisQuota quota, AnalysisRunner runner) {
        this.store = store;
        // 装配在启动期定死：provider 不热更新，运行期再查一次配置只会多一条分支
        this.analyzer = analyzers.current();
        this.props = props;
        this.quota = quota;
        this.runner = runner;
    }

    public record Outcome(News item, boolean cached) {
    }

    public boolean enabled() {
        return props.getAnalysis().isEnabled();
    }

    public boolean ready() {
        return enabled() && analyzer.ready();
    }

    public String modelName() {
        return analyzer.modelName();
    }

    public String usage() {
        return analyzer.usage();
    }

    // —— 以下四个是给页面读的额度快照，口径在 AnalysisQuota ——

    public long usedToday(String actor) {
        return quota.usedToday(actor);
    }

    public long usedToday() {
        return quota.usedToday();
    }

    public int dailyCap() {
        return quota.dailyCap();
    }

    public boolean capped(String actor, Integer actorCap) {
        return quota.capped(actor, actorCap);
    }

    /**
     * 分析一条被点击的电报。
     *
     * @param id       新闻 id
     * @param force    忽略 90 秒缓存，重新分析
     * @param actor    记账身份（guest / rw）
     * @param actorCap 该身份自己的上限，null 表示没有独立额度
     * @throws ApiException 503 功能未开/模型未就绪、404 不存在、400 导流内容、429 超额度、409 并发、502 模型失败
     */
    public Outcome analyzeNews(long id, boolean force, String actor, Integer actorCap) {
        Outcome prepared = prepareAnalyze(id, force, actor, actorCap);
        if (prepared.cached()) {
            return prepared;
        }
        return new Outcome(finishAnalyze(prepared.item(), actor, null), false);
    }

    /**
     * 开流前同步做完的前置：开关、就绪、找到条目、缓存、导流、配额、认领。
     *
     * <p>流式接口必须把这些拒绝留在开流之前（此时还能回普通 JSON 错误）；
     * 返回 cached=true 表示 90 秒内已有结论，不必再调用模型；否则 item 是已认领的行。
     *
     * @throws ApiException 与 {@link #analyzeNews} 相同
     */
    public Outcome prepareAnalyze(long id, boolean force, String actor, Integer actorCap) {
        requireOpen();
        News before = store.findById(id)
                .orElseThrow(() -> new ApiException(404, "NOT_FOUND", "id 不存在：" + id));

        if (!force && isFresh(before)) {
            return new Outcome(before, true);
        }

        rejectPromo(before);
        quota.require(actor, actorCap);
        return new Outcome(claimOrBusy(id), false);
    }

    /** 执行已认领的一条并把任何失败收敛成一句人话；原始信息留在执行器那行 WARN 里（按 id 能查）。 */
    public News finishAnalyze(News claimed, String actor, Consumer<String> onDelta) {
        try {
            if (onDelta == null) {
                runner.run(claimed, actor);
            } else {
                runner.run(claimed, actor, onDelta);
            }
            return store.findById(claimed.id()).orElse(claimed);
        } catch (Exception e) {
            // 原来把 e.getMessage() 原样回给前端，页面上就会出现 "Read timed out"、
            // 上游 401 的 JSON 片段这类东西 —— 用户读不懂，也没法据此做任何事。
            throw new ApiException(502, "MODEL_ERROR", "模型返回异常，稍后再试");
        }
    }

    /** 已认领但没能开跑（线程池拒绝）：标成 failed，别让它一直停在 analyzing。 */
    public void abortClaim(News claimed) {
        store.markFailed(claimed.id());
    }

    /** 功能关着和模型没配好是两种状态，页面提示也不同。 */
    private void requireOpen() {
        if (!enabled()) {
            throw new ApiException(503, "DISABLED", "分析功能已暂停");
        }
        if (!analyzer.ready()) {
            // 这句话会原样铺在页面上给同事看（前端把 503 的 message 当提示条），
            // 所以不写 DEEPSEEK_API_KEY、app.analysis.enabled 这类运维词 —— 看到它们的人
            // 既改不了配置也不知道该找谁。排障信息在启动日志（LlmKey 那两行）与
            // /api/agent/provider 的能力声明里，那里才是该看的地方；code=NOT_READY 留给脚本判断。
            throw new ApiException(503, "NOT_READY", "分析功能暂不可用，稍后再试");
        }
    }

    /**
     * 栏目导流（【风口研报】【盘中宝】这类）正文是荐股话术，结论必然是"利好某某板块"，
     * 分析它等于花钱买一句广告。
     *
     * <p>位置很关键：放在 {@link #isFresh} 之后 —— 历史上已经分析过的照常返回缓存，
     * 不因为新规则把旧结果藏起来；放在配额判断之前 —— 被拦的这条不扣次数，也不占别人的额度。
     */
    private void rejectPromo(News before) {
        if (TitleRules.isPromo(before.title())) {
            throw new ApiException(400, "PROMO_ITEM",
                    "该条是栏目导流（【…】开头），正文没有可分析的信息，建议直接看原文");
        }
    }

    /** 原子认领：两个人同时点同一条，只有一个拿到这行，另一个拿空 → BUSY。 */
    private News claimOrBusy(long id) {
        return store.claimOne(id).orElseThrow(
                () -> new ApiException(409, "BUSY", "这条正在分析中，稍等几秒"));
    }

    private boolean isFresh(News n) {
        if (!"done".equals(n.analysisStatus())) {
            return false;
        }
        Long at = n.analyzedAt();
        if (at == null) {
            return false;
        }
        return System.currentTimeMillis() / 1000 - at < FRESH_SECONDS;
    }
}
