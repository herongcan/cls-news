package com.herc.clsnews.job;

import com.herc.clsnews.ai.AnalysisQuota;
import com.herc.clsnews.ai.AnalysisRunner;
import com.herc.clsnews.ai.Analyzer;
import com.herc.clsnews.ai.Analyzers;
import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 后台分析链路：每 10 秒捞几条 pending 出来分析。
 *
 * <p>它只管「节奏」和「什么时候收手」：一次拿 {@value #BATCH} 条、连续失败两条就中止本轮
 * 并把还没轮到的打回 pending。至于一条具体怎么记账、怎么调模型、失败怎么标状态，
 * 和手动点击共用 {@link AnalysisRunner} —— 以前这段是两边各抄一遍的。
 *
 * <p>两个拦截点都不该静默：未就绪和超额度的旧实现是静默 return，表现为「新消息永远停在
 * 待分析、日志一个字都没有」。这里各自只报一次（状态恢复时再报一次恢复），避免 10 秒刷一条。
 */
@Component
@ConditionalOnProperty(prefix = "app.analysis", name = {"enabled", "auto"}, havingValue = "true")
@Slf4j
public class AnalysisWorker {

    private static final int BATCH = 3;

    /** 连续失败到这个数就认为 key/余额/网络出了问题，本轮先停。 */
    private static final int MAX_FAILURES_IN_ROW = 2;

    private final NewsStore store;
    private final Analyzer analyzer;
    private final AnalysisQuota quota;
    private final AnalysisRunner runner;

    private boolean warnedNotReady = false;
    private boolean warnedCapped = false;

    public AnalysisWorker(NewsStore store, Analyzers analyzers, AnalysisQuota quota, AnalysisRunner runner) {
        this.store = store;
        this.analyzer = analyzers.current();
        this.quota = quota;
        this.runner = runner;
    }

    @Scheduled(fixedDelay = 10_000, initialDelay = 20_000)
    public void tick() {
        // 没配好 key 就直接不干。不能让它一条条去撞墙：那会把所有 pending 都刷成 failed，
        // 补好 key 之后还得手动 retry-failed 才能救回来。留在 pending 里等着是更对的状态。
        // 少了 enabled 那一半判断：本 Bean 的 @ConditionalOnProperty 已经要求 enabled=true
        if (!analyzer.ready()) {
            if (!warnedNotReady) {
                log.error("分析实现未就绪（原因见上面「模型 key」那行），后台分析暂停；"
                        + "新闻采集不受影响。配好后重启会自动继续。");
                warnedNotReady = true;
            }
            return;
        }
        if (warnedNotReady) {
            log.info("分析实现已就绪，恢复后台分析");
            warnedNotReady = false;
        }

        if (quota.capped()) {
            if (!warnedCapped) {
                log.warn("今日分析已达上限 {} 条，后台分析暂停到明天（app.analysis.daily-cap 可调）",
                        quota.dailyCap());
                warnedCapped = true;
            }
            return;
        }
        warnedCapped = false;

        List<News> batch = store.claimPending(BATCH);
        int failedInRow = 0;
        for (int i = 0; i < batch.size(); i++) {
            News n = batch.get(i);
            try {
                runner.run(n, AnalysisRunner.AUTO_ACTOR);
                failedInRow = 0;
            } catch (Exception e) {
                failedInRow++;
                // 连续失败说明 key/余额/网络出了问题，继续打只会白烧时间和请求，这一轮先停
                if (failedInRow >= MAX_FAILURES_IN_ROW) {
                    // 本批里还没轮到的几条已经被 claim 成 analyzing 了，必须打回 pending，
                    // 否则它们会一直挂着，直到下次重启被 housekeeping 捡回来 —— 期间无声无息。
                    List<Long> rest = batch.subList(i + 1, batch.size()).stream().map(News::id).toList();
                    int back = store.releaseClaims(rest);
                    log.error("连续 {} 条分析失败，本轮中止（{} 条回退到 pending）。检查 key、余额或网络",
                            failedInRow, back);
                    return;
                }
            }
        }
    }
}
