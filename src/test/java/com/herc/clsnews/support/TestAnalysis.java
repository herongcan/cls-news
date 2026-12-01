package com.herc.clsnews.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.ai.AnalysisQuota;
import com.herc.clsnews.ai.AnalysisRunner;
import com.herc.clsnews.ai.AnalysisService;
import com.herc.clsnews.ai.Analyzer;
import com.herc.clsnews.ai.Analyzers;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.NewsStore;

import java.time.Clock;

/**
 * 测试用的分析链路装配。
 *
 * <p>链路拆成「额度 / 执行 / 编排」三个对象之后，用例只关心其中一个时不必把三个都拼一遍 ——
 * 但也正因为拆开了，想单独测额度就直接 new {@code AnalysisQuota}，不必再经过整个服务。
 */
public final class TestAnalysis {

    private TestAnalysis() {
    }

    public static AnalysisQuota quota(NewsStore store, AppProps props, Clock clock) {
        return new AnalysisQuota(store, props, clock);
    }

    /** 手动链路的完整装配，配一个假分析实现。 */
    public static AnalysisService service(NewsStore store, Analyzer analyzer, AppProps props, Clock clock) {
        Analyzers analyzers = TestAnalyzers.single(analyzer);
        return new AnalysisService(store, analyzers, props,
                quota(store, props, clock),
                new AnalysisRunner(store, analyzers, new ObjectMapper()));
    }
}
