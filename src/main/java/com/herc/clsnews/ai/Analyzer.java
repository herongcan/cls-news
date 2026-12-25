package com.herc.clsnews.ai;

import com.herc.clsnews.model.News;

import java.util.function.Consumer;

/**
 * 单条电报的分析实现。一个实现就是一个可选的 {@code app.analysis.provider} 取值。
 *
 * <p>实现只负责「给一条新闻，要一份结构化结论」，不碰配额、状态迁移和落库 ——
 * 那些在 {@code AnalysisService}（手动）与 {@code AnalysisWorker}（后台）两条链路里共用。
 *
 * <p>{@link #id()} 是装配键、{@link #ready()} 是运行时能力、{@link #requiresKey()} 说明
 * 「没配 key」到底算不算故障。三者分开，装配点才能给出准确的一句话，而不是把
 * 「选了谁」和「能不能用」混在实现自己的构造日志里。
 */
public interface Analyzer {

    /**
     * 配置里写的名字，如 {@code deepseek} / {@code stub}。装配键，改了等于改部署配置。
     */
    String id();

    /** 模型名，给页面和日志看（{@code /api/status} 的 {@code analysisProvider}）。 */
    String modelName();

    /**
     * 是否需要模型 key 才可用。
     *
     * <p>stub 这种占位实现不需要 key：它注定要抛异常，缺 key 不是故障，
     * 装配点不该为它打一条 ERROR 让人以为部署出问题了。
     */
    default boolean requiresKey() {
        return false;
    }

    /** 现在能不能真的发请求。缺 key、上游未配置时返回 false，采集链路不受影响。 */
    default boolean ready() {
        return true;
    }

    /** 累计用量，给页面显示；不统计的实现返回空串。 */
    default String usage() {
        return "";
    }

    /**
     * 一行自描述，装配点把它打进启动日志。
     *
     * <p>有了它，实现就不必在构造函数里自己宣布「我就绪了」—— 没被选中的实现
     * 不该留下任何日志，否则日志会同时出现两套 provider 的状态，看的人会以为冲突。
     */
    default String describe() {
        return "model=" + modelName();
    }

    AnalysisResult analyze(News news) throws Exception;

    /**
     * 流式分析：模型每吐出一段正文就回调一次 {@code onDelta}，返回值与非流式相同。
     *
     * <p>默认实现不流式（直接走 {@link #analyze(News)}）；{@code DeepSeekAnalyzer} 覆盖为真实增量。
     */
    default AnalysisResult analyze(News news, Consumer<String> onDelta) throws Exception {
        return analyze(news);
    }
}
