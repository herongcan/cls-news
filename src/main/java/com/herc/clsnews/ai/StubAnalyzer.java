package com.herc.clsnews.ai;

import com.herc.clsnews.model.News;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 占位实现：{@code app.analysis.provider=stub}（也是留空时的缺省值）。
 *
 * <p>它的存在意义是让「没配模型」这件事以「点了分析会报错」的形式出现，而不是
 * 启动期找不到 Bean。所以它不需要 key，也不该被装配点当成故障播报。
 */
@Component
@Slf4j
public class StubAnalyzer implements Analyzer {

    /** 配置留空时用它。 */
    public static final String ID = "stub";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public AnalysisResult analyze(News news) {
        log.debug("StubAnalyzer 被调用，news.id={}", news.id());
        throw new UnsupportedOperationException(
                "大模型尚未接入：实现 com.herc.clsnews.ai.Analyzer，"
                        + "并在 application.yml 中设置 app.analysis.provider 与 enabled=true");
    }

    @Override
    public String modelName() {
        return "stub";
    }
}
