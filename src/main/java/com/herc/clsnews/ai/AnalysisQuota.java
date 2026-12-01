package com.herc.clsnews.ai;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.error.ApiException;
import com.herc.clsnews.store.NewsStore;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;

/**
 * 分析额度的唯一口径：今天用了几次、上限多少、还能不能点。
 *
 * <p>数量存在 {@code analysis_call} 表里而不是内存计数器 —— 重启不丢，而且手动点击与后台
 * 自动分析共用同一本账（后台用 {@link AnalysisRunner#AUTO_ACTOR} 记账，不算进游客额度）。
 *
 * <p>「今天」按 {@code app.timezone} 算（注入的 {@link Clock}）：服务器跑 UTC 时，
 * 配额不该在北京时间 08:00 重置。这条边界由 {@code AnalysisQuotaTest} 钉住。
 *
 * <p>从 {@code AnalysisService} 拆出来，是因为它跟「怎么调模型」没有关系：一个读账本，
 * 一个发请求。合在一起时，服务类里 5 个依赖有 3 个只是为了算次数。
 */
@Component
public class AnalysisQuota {

    private final NewsStore store;
    private final AppProps props;
    private final Clock clock;

    public AnalysisQuota(NewsStore store, AppProps props, Clock clock) {
        this.store = store;
        this.props = props;
        this.clock = clock;
    }

    public long usedToday(String actor) {
        long startOfDay = LocalDate.now(clock).atStartOfDay(clock.getZone()).toEpochSecond();
        return store.countCallsSince(startOfDay, actor);
    }

    public long usedToday() {
        return usedToday(null);
    }

    public int dailyCap() {
        return props.getAnalysis().getDailyCap();
    }

    /** 全站是否已打满。后台链路只看这一个，它不区分 actor。 */
    public boolean capped() {
        return usedToday() >= dailyCap();
    }

    /**
     * 某个人还能不能点。
     *
     * @param actor    记账身份，null 表示只看全站
     * @param actorCap 该身份自己的上限，null 表示没有独立额度（如主账号）
     */
    public boolean capped(String actor, Integer actorCap) {
        if (usedToday() >= dailyCap()) {
            return true;
        }
        return actorCap != null && usedToday(actor) >= actorCap;
    }

    /**
     * 额度不足时直接抛 429。文案分开写：游客看到「已达上限 300 条」会以为是系统坏了，
     * 而主账号看到「游客账号今日 10 次已用完」同样莫名其妙。
     *
     * @throws ApiException 429 CAPPED
     */
    public void require(String actor, Integer actorCap) {
        if (usedToday() >= dailyCap()) {
            // 必须明说，否则用户只会重复点，把次数白耗在上限判断上。
            // 「调 app.analysis.daily-cap 可放宽」这句不写：看页面的人是同事，不是改配置的人
            throw new ApiException(429, "CAPPED", "今日分析已达上限 " + dailyCap() + " 条，明天再试");
        }
        if (actorCap != null && usedToday(actor) >= actorCap) {
            throw new ApiException(429, "CAPPED", "游客账号今日 " + actorCap + " 次分析已用完，明天再试");
        }
    }
}
