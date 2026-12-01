package com.herc.clsnews.job;

import com.herc.clsnews.agent.AgentGate;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.metrics.AiMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.search.Search;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 定时把几个关键指标打成一行日志，供 {@code docker logs} / {@code journalctl} 直接翻。
 *
 * <p>为什么不用 {@code /actuator/metrics} 看：那个端点一个指标一个请求，还要先换 Bearer；
 * 想知道「这五分钟发生了什么」得自己轮询、再拿两次读数心算差分。这里一行带增量，grep 就有。
 *
 * <p>开的时机只在启动期（{@code app.metrics.enabled}），没有热关接口 —— 理由在
 * {@code AppProps.Metrics} 的注释里。
 *
 * <p>本类不做任何 IO：调度池只有 4 个线程，同池跑着采集、分析轮询和索引入队，
 * 这里多一次查库或 HTTP 就可能顶掉它们。读 meter 只是内存里的 map 遍历。
 */
@Component
@ConditionalOnProperty(prefix = "app.metrics", name = "enabled", havingValue = "true")
@Slf4j
public class MetricsDigest {

    private static final double MB = 1024 * 1024;

    /**
     * 首行延迟。和下面的 {@code initialDelay} 共用同一个常量 —— 播报里写的「首行在启动后 60 秒」
     * 如果和注解里的数各写一份，改了注解忘了改文案，就是另一个「静默不一致」。
     */
    static final long FIRST_DELAY_MS = 60_000;

    private final MeterRegistry meters;
    private final AgentGate gate;

    // 上一次的累计值。只打累计看不出「最近做了什么」，差分才有信息量
    private long lastGcCount;
    private long lastGcNanos;
    private long lastHttpCount;
    private long lastHttpNanos;
    private long last4xx;
    private long last5xx;
    private long lastLlmCount;
    private long lastLlmNanos;

    public MetricsDigest(MeterRegistry meters, AppProps props, AgentGate gate) {
        this.meters = meters;
        this.gate = gate;
        // 启动就说一句，否则「有没有生效」只能靠等 5 分钟、看日志里有没有 METRICS 来判断。
        // 实际踩过：IDE 里改了代码，进程还是启动前那次编译的产物，控制台一片安静，
        // 分不清是「没生效」还是「还没到点」—— 有这一行，安静就一定意味着 bean 没起来
        log.info("控制台指标摘要已开启 · 间隔 {}，首行在启动后 {}",
                human(props.getMetrics().getIntervalMs()), human(FIRST_DELAY_MS));
    }

    @Scheduled(fixedDelayString = "${app.metrics.interval-ms:300000}", initialDelay = FIRST_DELAY_MS)
    public void tick() {
        try {
            log.info("METRICS {}", line());
        } catch (Exception e) {
            // 监控自己抛异常是最糟的失败方式：调度器会把它当成任务异常，
            // 而人看到的只是「日志没了」。宁可少打一行，也不让它冒出去
            log.debug("指标摘要跳过：{}", e.toString());
        }
    }

    /**
     * 拼一行摘要并推进差分基准。包内可见是为了能直接单测，不必等调度器。
     *
     * <p>字段顺序固定（heap / threads / cpu / gc / http / pool / llm / agent / uptime），
     * 改了就等于让历史日志不可比，所以测试里对格式有断言。
     *
     * <p>只有 heap / threads / cpu / pool 是瞬时值，其余全是「本轮增量[进程累计]」。
     * 一个数只回答一个问题：heap 回答「够不够」，gc 回答「刚忙不忙」，llm 回答「模型这条链花了多久」。
     */
    String line() {
        // 一律 gauges() 求和，不用 Search#gauge()：area=heap 下有 Eden/Survivor/Old 多个池，
        // gauge() 匹配到多个时会抛 "expected one matching meter"，而这个任务的异常是静默的
        double heapUsed = sum("jvm.memory.used", "area", "heap", false) / MB;
        double heapMax = sum("jvm.memory.max", "area", "heap", true) / MB;
        double threads = sum("jvm.threads.live", null, null, false);
        // process.cpu.usage 取自 OperatingSystemMXBean#getProcessCpuLoad，按**全机核数归一**：
        // 0.0 = 完全空闲，1.0 = 所有核都被本进程跑满（10 核机器上一个满负荷线程只有 10%）。
        // 所以这里的百分比要连同机器核数一起读，不能当成「几个核」
        double cpuPercent = sum("process.cpu.usage", null, null, false) * 100;

        long[] gc = totals("jvm.gc.pause");
        String gcSeg = segment(gc[0] - lastGcCount, gc[1] - lastGcNanos, gc[0], gc[1]);
        lastGcCount = gc[0];
        lastGcNanos = gc[1];

        long[] http = totals("http.server.requests");
        long[] err = errors("http.server.requests");
        String httpSeg = httpSegment(http[0] - lastHttpCount, http[1] - lastHttpNanos,
                err[0] - last4xx, err[1] - last5xx, http[0], http[1]);
        lastHttpCount = http[0];
        lastHttpNanos = http[1];
        last4xx = err[0];
        last5xx = err[1];

        // 模型调用：分析和问答共用一个 timer，靠 tag op 分开。这里合起来打一条总账，
        // 「谁慢」去 /actuator/metrics/cls.llm.call?tag=op:agent 看
        long[] llm = totals(AiMetrics.LLM_CALL);
        String llmSeg = segment(llm[0] - lastLlmCount, llm[1] - lastLlmNanos, llm[0], llm[1]);
        lastLlmCount = llm[0];
        lastLlmNanos = llm[1];

        // 连接池：这个项目最容易出事的地方（SQLite 单写者 + maximum-pool-size=4）。
        // pending 一旦非 0，接下来就是 busy_timeout 到点报错
        double poolActive = sum("hikaricp.connections.active", null, null, false);
        double poolMax = sum("hikaricp.connections.max", null, null, false);
        double poolPending = sum("hikaricp.connections.pending", null, null, false);

        return String.format(Locale.ROOT,
                "heap=%s threads=%s cpu=%.1f%% gc=%s http=%s pool=%.0f/%.0f/%.0f"
                        + " llm=%s agent=ok%.0f/fail%.0f/busy=%d/%d uptime=%s",
                heap(heapUsed, heapMax), threadSeg(threads), cpuPercent, gcSeg, httpSeg,
                poolActive, poolMax, poolPending, llmSeg,
                count(AiMetrics.AGENT_RUN, "ok"), count(AiMetrics.AGENT_RUN, "fail"),
                gate.inUse(), gate.limit(), uptime());
    }

    /**
     * {@code threads=34(busy 3)}：只有总数分不清「线程多」和「线程忙」。
     *
     * <p>{@code tomcat.threads.busy} 由 Spring Boot 的 TomcatMetrics 注册，正常情况下一定有；
     * 缺了给 {@code ?} 而不是 0 —— 0 会被读成「没人访问」，正好抹掉最该看到的那个状态。
     */
    private String threadSeg(double threads) {
        // 用 gauges() 而不是 gauge()：后者在匹配到多个 meter 时抛异常，而本任务的异常是静默的
        var busy = meters.find("tomcat.threads.busy").gauges();
        if (busy.isEmpty()) {
            return String.format(Locale.ROOT, "%.0f(busy ?)", threads);
        }
        return String.format(Locale.ROOT, "%.0f(busy %.0f)", threads,
                busy.stream().mapToDouble(Gauge::value).filter(v -> !Double.isNaN(v)).sum());
    }


    /**
     * 同名 meter 的 gauge 求和。
     *
     * @param tagKey       为 null 表示不按 tag 过滤
     * @param positiveOnly 滤掉非正值：{@code jvm.memory.max} 在未定义的池上是 -1，加起来会把总量算小
     */
    private double sum(String name, String tagKey, String tagValue, boolean positiveOnly) {
        Search s = tagKey == null ? meters.find(name) : meters.find(name).tag(tagKey, tagValue);
        return s.gauges().stream()
                .mapToDouble(Gauge::value)
                .filter(v -> !Double.isNaN(v))
                .filter(v -> !positiveOnly || v > 0)
                .sum();
    }

    /**
     * Timer 的 {次数, 总耗时纳秒}。
     *
     * <p>{@code http.server.requests} 按 uri × method × status 拆成几十个 meter，
     * 这里求和成一条总账 —— 逐个打出来只会把有用的那行淹掉。
     */
    private long[] totals(String name) {
        long count = 0;
        long nanos = 0;
        for (Timer t : meters.find(name).timers()) {
            count += t.count();
            nanos += (long) t.totalTime(TimeUnit.NANOSECONDS);
        }
        return new long[]{count, nanos};
    }

    /**
     * 4xx / 5xx 的累计次数。
     *
     * <p>只按 tag 里 status 的首位数字分档：`http.server.requests` 的 status 是 `200`/`429`/`503`
     * 这种具体码，逐码打出来没有意义 —— 要回答的是「有没有在报错」，不是「哪个码最多」。
     * 精确到码去 `/actuator/metrics/http.server.requests?tag=status:503`。
     */
    private long[] errors(String name) {
        long c4 = 0;
        long c5 = 0;
        for (Timer t : meters.find(name).timers()) {
            String status = t.getId().getTag("status");
            if (status == null || status.isEmpty()) {
                continue;
            }
            char c = status.charAt(0);
            if (c == '4') {
                c4 += t.count();
            } else if (c == '5') {
                c5 += t.count();
            }
        }
        return new long[]{c4, c5};
    }

    /** {@code +本轮增量[进程累计]}：括号里是为了知道这个数是「刚发生的」还是「开机到现在一直如此」。 */
    private static String segment(long dCount, long dNanos, long totalCount, long totalNanos) {
        return "+" + dCount + "/" + millis(dNanos) + "[" + totalCount + "/" + duration(totalNanos) + "]";
    }

    /**
     * http 的增量里多挂一格 {@code (4xx N 5xx N)}。
     *
     * <p>只看总次数和总耗时，一次 500 和一次 200 长得一样；错误率是这一行唯一能立刻改变判断的数。
     * 零错误也照打，不留空 —— 格式固定，历史日志才能用同一套 grep。
     */
    private static String httpSegment(long dCount, long dNanos, long d4, long d5,
                                      long totalCount, long totalNanos) {
        return "+" + dCount + "(4xx" + d4 + " 5xx" + d5 + ")/" + millis(dNanos)
                + "[" + totalCount + "/" + duration(totalNanos) + "]";
    }

    /** 计数器按 tag 求和。meter 还不存在时给 0：第一行日志里没有问答是事实，不是故障。 */
    private double count(String name, String result) {
        return meters.find(name).tag("result", result).counters().stream()
                .mapToDouble(Counter::count)
                .sum();
    }

    private static String heap(double usedMb, double maxMb) {
        // max 全为 -1（未定义）时给 ?，而不是 0 —— 0 看起来像「堆真的没了」
        return maxMb > 0
                ? String.format(Locale.ROOT, "%.0f/%.0fMB", usedMb, maxMb)
                : String.format(Locale.ROOT, "%.0fMB/?", usedMb);
    }

    /** 把毫秒说成人话，只用于启动播报。 */
    private static String human(long ms) {
        if (ms < 60_000) return (ms / 1000) + " 秒";
        long minutes = ms / 60_000;
        return ms % 60_000 == 0
                ? minutes + " 分钟"
                : String.format(Locale.ROOT, "%.1f 分钟", ms / 60_000.0);
    }

    private static String millis(long nanos) {
        return (nanos / 1_000_000) + "ms";
    }

    /**
     * 不足 1 秒就留在毫秒，不要一律转成秒。
     *
     * <p>实测第一次冒烟时 `gc=+2/10ms[2/0.0s]` —— 累计 10ms 被 {@code %.1fs} 舍成 0.0s，
     * 读起来像「一次 GC 都没发生过」，正好和它想说明的事相反。
     */
    private static String duration(long nanos) {
        return nanos < 1_000_000_000L ? millis(nanos) : String.format(Locale.ROOT, "%.1fs", nanos / 1e9);
    }

    /**
     * 用 JVM 自己的 uptime，不读 {@code process.uptime} 指标：那个 meter 由 micrometer 的
     * {@code UptimeMetrics} 提供，是否注册取决于版本与自动配置，缺了会静默变成 0，
     * 而 0 看起来像「刚重启」—— 一个会撒谎的数比没有这个数更糟。
     */
    private static String uptime() {
        long s = ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
        if (s < 60) return s + "s";
        if (s < 3600) return (s / 60) + "m";
        return (s / 3600) + "h" + ((s % 3600) / 60) + "m";
    }
}
