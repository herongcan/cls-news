package com.herc.clsnews.support;

import com.herc.clsnews.ai.Analyzer;
import com.herc.clsnews.ai.Analyzers;
import com.herc.clsnews.config.AppProps;

import java.util.List;

/**
 * 测试用的分析装配。
 *
 * <p>业务代码只拿 {@link Analyzers}，测试里塞一个假实现进来时不必再改配置 ——
 * {@link #single} 直接把 {@code app.analysis.provider} 设成这个假实现的 id，
 * 免得每个用例都要记住「假实现叫什么、配置该怎么写」。
 */
public final class TestAnalyzers {

    private TestAnalyzers() {
    }

    public static Analyzers single(Analyzer analyzer) {
        AppProps props = new AppProps();
        props.getAnalysis().setProvider(analyzer.id());
        return new Analyzers(List.of(analyzer), props);
    }
}
