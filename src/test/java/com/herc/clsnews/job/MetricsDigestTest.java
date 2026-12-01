package com.herc.clsnews.job;

import com.herc.clsnews.agent.AgentGate;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.metrics.AiMetrics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 控制台指标摘要：一行里的每个数都得是「能直接用」的。
 *
 * <p>这块最容易出的错不是抛异常，是**数字看着像对但其实算错了** —— 比如把 G1 的一个池
 * 当成整个堆、或者只打累计值让人误以为「刚才什么都没发生」。所以这里断的是具体数值与差分。
 */
class MetricsDigestTest {

    private MeterRegistry meters;
    private MetricsDigest digest;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        AppProps props = new AppProps();
        digest = new MetricsDigest(meters, props, new AgentGate(props));
    }

    @Test
    @DisplayName("字段顺序固定：改了等于让历史日志不可比")
    void fieldOrderIsPinned() {
        // 用子序列而不是整串正则：段里还嵌着括号（threads=34(busy 3)、http=+1(4xx0 5xx0)），
        // 写死空格位置的正则会在下一次加字段时变成绊脚石，而这里要钉的只是「顺序」
        assertThat(digest.line()).containsSubsequence(
                "heap=", " threads=", " cpu=", " gc=", " http=", " pool=", " llm=", " agent=", " uptime=");
    }

    @Test
    @DisplayName("线程数带 busy：只有总数分不清「线程多」和「线程忙」")
    void threadsShowBusyCount() {
        Gauge.builder("jvm.threads.live", () -> 34d).register(meters);
        Gauge.builder("tomcat.threads.busy", () -> 3d).register(meters);
        assertThat(digest.line()).contains("threads=34(busy 3)");
    }

    @Test
    @DisplayName("tomcat.threads.busy 缺失时给 ?，不给 0 —— 0 会被读成「没人访问」")
    void missingBusyIsQuestionMark() {
        Gauge.builder("jvm.threads.live", () -> 34d).register(meters);
        assertThat(digest.line()).contains("threads=34(busy ?)");
    }

    @Test
    @DisplayName("http 增量里带 4xx / 5xx：一次 500 和一次 200 在总账里长得一样")
    void httpSplitsErrors() {
        meters.timer("http.server.requests", "uri", "/api/news", "status", "200")
                .record(10, TimeUnit.MILLISECONDS);
        meters.timer("http.server.requests", "uri", "/api/agent", "status", "429")
                .record(20, TimeUnit.MILLISECONDS);
        meters.timer("http.server.requests", "uri", "/api/agent", "status", "503")
                .record(30, TimeUnit.MILLISECONDS);
        // UNKNOWN（客户端连接中断）不是码，不能算进 4xx/5xx
        meters.timer("http.server.requests", "uri", "/api/news", "status", "UNKNOWN")
                .record(1, TimeUnit.MILLISECONDS);

        assertThat(digest.line())
                .as("次数含 UNKNOWN，错误只按首位数字分档")
                .contains("http=+4(4xx1 5xx1)/61ms[4/61ms]");
        assertThat(digest.line())
                .as("没有新请求时两个错误增量也归零")
                .contains("http=+0(4xx0 5xx0)/0ms[4/");
    }

    @Test
    @DisplayName("llm 是模型调用的次数与耗时，agent 是问答终态与并发占用")
    void llmAndAgentSegments() {
        meters.timer(AiMetrics.LLM_CALL, "op", AiMetrics.OP_AGENT).record(2, TimeUnit.SECONDS);
        meters.timer(AiMetrics.LLM_CALL, "op", AiMetrics.OP_ANALYSIS).record(1, TimeUnit.SECONDS);
        meters.counter(AiMetrics.AGENT_RUN, "result", "ok").increment(2);
        meters.counter(AiMetrics.AGENT_RUN, "result", "fail").increment();

        assertThat(digest.line())
                .as("两个 op 合成一条总账；增量按毫秒、累计满 1 秒才换秒")
                .contains("llm=+2/3000ms[2/3.0s]")
                .contains("agent=ok2/fail1/busy=0/4");

        assertThat(digest.line())
                .as("没有新调用：增量为 0，累计不动")
                .contains("llm=+0/0ms[2/");
    }

    @Test
    @DisplayName("问答占用是瞬时值：有人进来就该涨，走后落回 0")
    void agentBusyReflectsGate() {
        AppProps props = new AppProps();
        props.getAgent().setMaxConcurrent(2);
        AgentGate gate = new AgentGate(props);
        MetricsDigest withGate = new MetricsDigest(meters, props, gate);

        assertThat(gate.tryEnter()).isTrue();
        assertThat(withGate.line()).contains("agent=ok0/fail0/busy=1/2");
        gate.leave();
        assertThat(withGate.line()).contains("busy=0/2");
    }

    @Test
    @DisplayName("堆是各池之和，不是一个池；max 为 -1 的池不计入")
    void heapSumsAcrossPools() {
        gauge("jvm.memory.used", 100 * 1024 * 1024.0, "G1 Eden Space");
        gauge("jvm.memory.used", 200 * 1024 * 1024.0, "G1 Old Gen");
        gauge("jvm.memory.max", 512 * 1024 * 1024.0, "G1 Old Gen");
        // 未定义的池给 -1；把它加起来会把「堆上限」算小，然后看着像快满了
        gauge("jvm.memory.max", -1.0, "G1 Survivor Space");

        assertThat(digest.line())
                .as("只取第一个池会得到 100MB，比真实用量少了一半")
                .contains("heap=300/512MB");
    }

    @Test
    @DisplayName("gc 与 http 打的是本轮增量，括号里才是累计")
    void deltaSincePreviousTick() {
        meters.timer("jvm.gc.pause").record(31, TimeUnit.MILLISECONDS);
        meters.timer("jvm.gc.pause").record(20, TimeUnit.MILLISECONDS);
        meters.timer("http.server.requests", "uri", "/api/news").record(90, TimeUnit.MILLISECONDS);
        meters.timer("http.server.requests", "uri", "/api/status").record(90, TimeUnit.MILLISECONDS);

        String first = digest.line();
        assertThat(first)
                .as("首轮：增量 = 开机至今")
                .contains("gc=+2/51ms[2/51ms]");
        assertThat(first).as("http 按 uri 拆成两个 meter，要合成一条总账").contains("http=+2(4xx0 5xx0)/180ms[");

        // 没有任何新事件：增量必须归零，否则「最近在忙什么」这个问题就答不了
        String idle = digest.line();
        assertThat(idle).contains("gc=+0/0ms[2/").contains("http=+0(4xx0 5xx0)/0ms[2/");

        meters.timer("jvm.gc.pause").record(100, TimeUnit.MILLISECONDS);
        assertThat(digest.line())
                .as("累计仍是开机至今的总账，不跟着增量一起清")
                .contains("gc=+1/100ms[3/");
    }

    @Test
    @DisplayName("累计满 1 秒才切成秒，否则一律留在毫秒")
    void longTotalsSwitchToSeconds() {
        meters.timer("jvm.gc.pause").record(1500, TimeUnit.MILLISECONDS);
        assertThat(digest.line())
                .as("增量给毫秒（1500ms 比 1.5s 更能看出量级），累计给秒")
                .contains("gc=+1/1500ms[1/1.5s]");
    }

    @Test
    @DisplayName("指标还没出现时不抛异常，堆上限显示 ? 而不是 0")
    void missingMetersDoNotThrow() {
        assertThatCode(() -> digest.line()).doesNotThrowAnyException();
        assertThat(digest.line())
                .as("0/0MB 看起来像堆真的没了")
                .contains("heap=0MB/?")
                .contains("pool=0/0/0");
    }

    @Test
    @DisplayName("配置键与默认值钉住：@Scheduled 里的字符串写错不会报错，只会静默不生效")
    void configKeysArePinned() throws Exception {
        ConditionalOnProperty sw = MetricsDigest.class.getAnnotation(ConditionalOnProperty.class);
        assertThat(sw).isNotNull();
        assertThat(sw.prefix()).isEqualTo("app.metrics");
        assertThat(sw.name()).containsExactly("enabled");
        assertThat(sw.havingValue()).isEqualTo("true");

        Scheduled scheduled = MetricsDigest.class.getMethod("tick").getAnnotation(Scheduled.class);
        assertThat(scheduled.initialDelay())
                .as("启动播报里写的首行时间，必须和这里用的是同一个数")
                .isEqualTo(MetricsDigest.FIRST_DELAY_MS);
        assertThat(scheduled.fixedDelayString())
                .as("占位符名字改了而 yml 没改时，这里会静默回落到 300000")
                .contains("app.metrics.interval-ms");

        AppProps.Metrics defaults = new AppProps.Metrics();
        assertThat(defaults.isEnabled()).isTrue();
        assertThat(defaults.getIntervalMs()).as("默认 5 分钟").isEqualTo(300_000);
    }

    private void gauge(String name, double value, String id) {
        Gauge.builder(name, () -> value).tag("area", "heap").tag("id", id).register(meters);
    }
}
