package com.herc.clsnews.web;

import com.herc.clsnews.ai.AnalysisService;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.job.IngestJob;
import com.herc.clsnews.source.Sources;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.store.SettingsStore;
import com.herc.clsnews.store.VisitStore;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code /api/status} 那份快照的唯一拼装点。
 *
 * <p>它同时被两个地方消费：状态页（{@code GET /api/status}）和信息流首页
 * （{@code GET /api/news} 响应里的 {@code stats}）。以前这段拼装是 {@code NewsController}
 * 的一个私有方法，两份出口各调一次，字段顺序和取值靠「同一个方法」保证 —— 那是唯一的好处，
 * 代价是控制器得同时持有采集任务、来源装配、分析服务四个不相干的依赖，只为拼这个 Map。
 *
 * <p>现在拼装独立成 Bean，控制器只剩「加上 role 再返回」一行。
 *
 * <p>有一条口径必须注意：访客数只给 rw / ro，游客连聚合数都不给 ——
 * 这不是安全边界（真实闸门在 {@code BasicAuthFilter}），而是「别把内部数字铺在公开页面上」。
 */
@Component
public class StatusReport {

    private final NewsStore store;
    private final VisitStore visits;
    private final IngestJob ingest;
    private final Sources sources;
    private final AnalysisService analysis;
    private final AppProps props;
    private final Clock clock;
    private final SettingsStore settings;

    public StatusReport(NewsStore store, VisitStore visits, IngestJob ingest, Sources sources,
                        AnalysisService analysis, AppProps props, Clock clock, SettingsStore settings) {
        this.store = store;
        this.visits = visits;
        this.ingest = ingest;
        this.sources = sources;
        this.analysis = analysis;
        this.props = props;
        this.clock = clock;
        this.settings = settings;
    }

    /**
     * 按角色给一份快照。字段顺序稳定（{@link LinkedHashMap}），前端与测试都按它断言。
     *
     * @param role {@code rw} / {@code ro} / {@code guest}
     */
    public Map<String, Object> forRole(String role) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("total", store.count());
        s.put("pending", store.countByStatus("pending"));
        // 访客数字只给 rw / ro；游客连聚合数都不给。
        if (!BasicAuthFilter.ROLE_GUEST.equals(role)) {
            // 访客按「设备标识 + 自然日」去重：今日 = 今天来过的不同设备数，
            // 总 = 历史累计的不同设备数。拿不到 vid 的访问退回按 IP 算。
            String today = LocalDate.now(clock).toString();
            s.put("visitToday", visits.countToday(today));
            s.put("visitTotal", visits.countTotal());
        }
        s.put("source", sources.current().label());
        s.put("intervalMs", props.getIntervalMs());
        s.put("lastRunAt", ingest.getLastRunAt());
        s.put("lastFetched", ingest.getLastFetched());
        s.put("lastInserted", ingest.getLastInserted());
        s.put("lastError", ingest.getLastError());
        s.put("runs", ingest.getTotalRuns());
        s.put("fulltext", props.getDisplay().isFulltext());
        // 游客总闸：false 时前端的分析与问答入口要一起隐藏
        s.put("guestAiEnabled", settings.guestAiEnabled());
        s.put("analysisEnabled", analysis.enabled());
        // auto=false 是现在的默认：分析由用户点击触发，pending 表示「等你点」，不是「在排队」
        s.put("analysisAuto", props.getAnalysis().isAuto());
        s.put("analysisProvider", analysis.modelName());
        // 部署后第一眼看这个：false 说明 key 没配好，点击分析会全失败，但采集是正常的
        s.put("analysisReady", analysis.ready());
        // 配额按角色给：游客只看自己那 10 次，看到全站的 300 会以为额度很宽
        s.put("analyzedToday", analysis.usedToday(Roles.quotaActor(role)));
        s.put("analysisCap", Roles.effectiveCap(role, props, analysis.dailyCap()));
        s.put("analysisCapped", analysis.capped(Roles.quotaActor(role), Roles.capOf(role, props)));
        if (!analysis.usage().isBlank()) {
            s.put("analysisUsage", analysis.usage());
        }
        s.put("analyzed", store.countByStatus("done"));
        s.put("analysisFailed", store.countByStatus("failed"));
        return s;
    }
}
