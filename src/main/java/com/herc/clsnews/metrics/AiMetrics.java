package com.herc.clsnews.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

/**
 * 模型调用与问答结果的计数器。只存内存，不写库、不发请求。
 *
 * <p>为什么单独建一层而不是在 {@code job/MetricsDigest} 里直接量：调用点分散在分析（{@code ai}）
 * 和问答（{@code agent}）两条链路上，摘要任务只在「读」的那一侧。把「记录」放在调用点旁边，
 * 才不会出现「摘要里算了某个 meter，但没人往里写」的空跑。
 *
 * <p>两个名字就是对外契约，{@code MetricsDigest} 和 {@code /actuator/metrics} 都按它取：
 * <ul>
 *   <li>{@code cls.llm.call} — Timer，tag {@code op=analysis|agent}。数的是**真实发出的模型请求**，
 *       分析侧重试一次就记两次 —— 重试同样占时间、同样烧 token，把它漏掉会让平均值偏乐观</li>
 *   <li>{@code cls.agent.run} — Counter，tag {@code result=ok|fail}。数的是**一次问答**，
 *       不是一次模型调用（一次问答最多 5 次调用，混在一起就看不出「问了几个人」）</li>
 * </ul>
 *
 * <p>失败也记：{@code llm.call} 在 {@code finally} 里停表，所以超时（60 秒）那一次会以真实耗时
 * 落进总数 —— 这正是调 {@code timeout-ms} 时最想看的那部分。
 */
@Component
public class AiMetrics {

    /** 模型调用耗时。tag {@code op} 区分分析/问答，两者超时配置不同（30s / 60s）。 */
    public static final String LLM_CALL = "cls.llm.call";

    /** 一次问答的终态。tag {@code result=ok|fail}。 */
    public static final String AGENT_RUN = "cls.agent.run";

    public static final String OP_ANALYSIS = "analysis";
    public static final String OP_AGENT = "agent";

    private final MeterRegistry meters;

    public AiMetrics(MeterRegistry meters) {
        this.meters = meters;
    }

    /** 开始计时。配合 {@link #end(Timer.Sample, String)}，务必写在 finally 里。 */
    public Timer.Sample start() {
        return Timer.start(meters);
    }

    /**
     * 停表并记账。
     *
     * @param sample {@link #start()} 的返回值
     * @param op     {@link #OP_ANALYSIS} 或 {@link #OP_AGENT}；写错不会报错，只会多出一组没人读的 tag
     */
    public void end(Timer.Sample sample, String op) {
        sample.stop(meters.timer(LLM_CALL, "op", op));
    }

    /**
     * 记一次问答终态。
     *
     * @param ok true = 真的生成了回答（{@code markResearchSucceeded}），false = 任何原因没成
     */
    public void agentRun(boolean ok) {
        meters.counter(AGENT_RUN, "result", ok ? "ok" : "fail").increment();
    }
}
