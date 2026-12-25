package com.herc.clsnews.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.model.News;
import com.herc.clsnews.store.NewsStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.function.Consumer;

/**
 * 一条**已经认领到手**的电报，从记账到落库的这一段。
 *
 * <p>手动点击（{@link AnalysisService}）和后台批处理（{@code job.AnalysisWorker}）的区别只在
 * 「谁被选中、什么时候开始、失败几次收手」；一旦认领成功，后面的四步完全一样：
 * <ol>
 *   <li>先记账再调用 —— 调用失败时 token 往往也已经花出去了，事后记会让「一直失败一直重试」
 *       变成不计数量的黑洞；</li>
 *   <li>调模型；</li>
 *   <li>成功就写结论并打一条带 id 的 INFO；</li>
 *   <li>失败就把状态标成 failed 再抛出，让调用方决定是回 502 还是中止本轮。</li>
 * </ol>
 *
 * <p>这段以前在两条链路里各写一遍（连 {@code mapper.writeValueAsString} 都一样），
 * 差别只在日志和 actor —— 也就是任何一次修改都要记得改两处，漏一处就是
 * 「后台分析失败不标状态」这种只在夜里发生的问题。
 *
 * <p>它不做配额判断、不做导流拦截、不认领：那些是「选谁分析」的策略，
 * 属于各自链路的职责，混进来就又变成两条链路共用一个更大的 if。
 */
@Component
@Slf4j
public class AnalysisRunner {

    /** 后台自动分析在配额账本里的 actor，与游客/主账号分开计数。 */
    public static final String AUTO_ACTOR = "auto";

    private final NewsStore store;
    private final Analyzer analyzer;
    private final ObjectMapper mapper;

    public AnalysisRunner(NewsStore store, Analyzers analyzers, ObjectMapper mapper) {
        this.store = store;
        this.analyzer = analyzers.current();
        this.mapper = mapper;
    }

    /**
     * 执行一条并落库。
     *
     * @param claimed 已由 {@code claimOne} / {@code claimPending} 置为 analyzing 的行
     * @param actor   记账身份：{@code guest} / {@code rw} / {@link #AUTO_ACTOR}
     * @return 模型给的结论；调用方若要把整行回给前端，需自行重读（状态已变 done）
     * @throws Exception 模型调用或序列化失败；此时该行已被标记 failed
     */
    public AnalysisResult run(News claimed, String actor) throws Exception {
        return run(claimed, actor, null);
    }

    /**
     * 带流式回调的执行：{@code onDelta} 为 null 时走非流式模型调用（后台/普通接口），
     * 非 null 时把模型已生成的内容实时回调给调用方，其余记账与落库不变。
     */
    public AnalysisResult run(News claimed, String actor, Consumer<String> onDelta) throws Exception {
        store.recordCall(claimed.id(), actor);
        try {
            AnalysisResult r = onDelta == null
                    ? analyzer.analyze(claimed)
                    : analyzer.analyze(claimed, onDelta);
            store.saveAnalysis(claimed.id(), mapper.writeValueAsString(r), r.model());
            log.info("分析完成 id={} model={} sentiment={} conf={} actor={}",
                    claimed.id(), r.model(), r.sentiment(), r.confidence(), actor);
            return r;
        } catch (Exception e) {
            store.markFailed(claimed.id());
            log.warn("分析失败 id={} actor={}：{}", claimed.id(), actor, e.getMessage());
            throw e;
        }
    }
}
