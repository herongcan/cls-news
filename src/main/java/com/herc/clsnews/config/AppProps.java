package com.herc.clsnews.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * {@code app.*} 配置的唯一入口。
 *
 * <p>字段就是配置项，getter/setter 由 Lombok 生成 —— 这里曾经有 150 行手写访问器，
 * 加一个配置项要在四处改（字段、getter、setter、yml），改漏一处只会在启动时以
 * 「binding 失败」的形式暴露。现在只留字段和 {@code @ConfigurationProperties} 的绑定约定，
 * 布尔量的 {@code isXxx()} 命名也由 Lombok 保证一致。
 *
 * <p>嵌套配置用 {@code final} 字段持有实例、不生成 setter：由 Spring 绑定到既有对象上，
 * 外部代码无法把整块配置替换掉（{@code app.timezone} 这类顶层字段仍可被测试覆盖）。
 */
@Component
@ConfigurationProperties(prefix = "app")
@Getter
@Setter
public class AppProps {

    private String source = "cls-api";
    private long intervalMs = 90_000;
    private long initialDelayMs = 1_500;

    /**
     * 业务时区：日切、配额、时间展示都以它为准。
     *
     * <p>原来各处以 {@code ZoneId.systemDefault()} 和硬编码 {@code Asia/Shanghai} 混用，
     * 服务器跑在 UTC 上时「分析今日额度」在北京时间 08:00 重置、问答额度却在 00:00 重置，
     * 同一天的两本账对不上。现在只在这里定义一次，注入的 {@link java.time.Clock} 用它。
     */
    private String timezone = "Asia/Shanghai";

    private final Display display = new Display();
    private final Analysis analysis = new Analysis();
    private final Agent agent = new Agent();
    private final Http http = new Http();
    private final Security security = new Security();
    private final Rag rag = new Rag();
    private final Metrics metrics = new Metrics();

    @Getter
    @Setter
    public static class Agent {
        private boolean enabled = true;
        private int dailyCap = 100;
        private int guestDailyCap = 5;
        // 每天最多「发起」几次，含失败。dailyCap 数成功、管体验；这个数尝试、管账单
        private int dailyAttemptCap = 300;
        // 同时进行的问答数，0 = 不限
        private int maxConcurrent = 4;
        private int maxTokensOut = 8_000;
        private int timeoutMs = 60_000;
        private double temperature = 0.2;
        private String model = "";
        private String baseUrl = "";
        private String provider = "deepseek";
        private boolean supportsTools = true;
        private boolean supportsStream = true;
        private boolean supportsStreamUsage = true;
        private int contextWindow = 128_000;
        private boolean probeOnStart = false;
        private String apiKey = "";
    }

    @Getter
    @Setter
    public static class Security {
        private boolean enabled = false;
        private String username = "admin";
        private String password = "";
        private String[] permitPaths = {"/healthz"};
        private String readOnly = "";
        private String guest = "";
        private int guestDailyCap = 10;
        // 游客能否用分析与自由问答的初始默认值；admin 改过以后以 setting 表为准
        private boolean guestAiEnabled = true;
        private boolean trustForwardedHeaders = false;

        private java.time.Duration tokenAccessTtl = java.time.Duration.ofMinutes(30);
        private java.time.Duration tokenRefreshTtl = java.time.Duration.ofDays(7);

        private int loginMaxFails = 5;
        private java.time.Duration loginLock = java.time.Duration.ofMinutes(15);
        private java.time.Duration loginFailDelay = java.time.Duration.ofMillis(200);
        private java.time.Duration loginMaxDelay = java.time.Duration.ofSeconds(2);
    }

    @Getter
    @Setter
    public static class Display {
        private boolean fulltext = true;
    }

    @Getter
    @Setter
    public static class Analysis {
        private boolean enabled = false;
        private boolean auto = false;
        private String provider = "stub";
        private int dailyCap = 300;
        private String apiKey = "";
        private String baseUrl = "https://api.deepseek.com";
        private String model = "deepseek-flash";
        private int timeoutMs = 30_000;
        private double temperature = 0.2;
        private int maxTokens = 2000;
    }

    @Getter
    @Setter
    public static class Http {
        private int timeoutMs = 12_000;
        private String userAgent;
        private String referer;
    }

    @Getter
    @Setter
    public static class Rag {
        /**
         * 检索默认时间窗。工具描述写进 {@code @ToolParam(description=...)}，而注解值必须是
         * 编译期常量，所以这个默认值提到常量里共用一份 —— 否则描述里的"180 天"会随配置漂移。
         */
        public static final int DEFAULT_DAYS = 180;

        private boolean indexEnabled = false;
        // 默认开：前端搜索默认语义，关掉等于每次搜索先吃一次 503 再降级
        private boolean searchEnabled = true;
        private long indexIntervalMs = 60_000;
        private int batchSize = 16;
        private int defaultDays = DEFAULT_DAYS;
        private int topK = 20;
        private double minScore = 0.45;
        private int searchPerMinute = 30;
        private int searchGlobalPerMinute = 120;
        private final Embedding embedding = new Embedding();

        @Getter
        @Setter
        public static class Embedding {
            private String baseUrl = "https://api.siliconflow.cn";
            private String apiKey = "";
            private String model = "BAAI/bge-m3";
            private int dimensions = 1024;
            private String indexVersion = "bge-m3-1024-v1";
            private int timeoutMs = 15_000;
        }
    }

    /**
     * 控制台指标摘要（见 {@code job/MetricsDigest}）。
     *
     * <p>开不开只在启动期决定，不提供热关接口：多一个可写端点就多一条运维面，而这个功能的
     * 用途是「在的时候不碍事、出事时刚好有」。要关就改这个值重启。
     */
    @Getter
    @Setter
    public static class Metrics {
        private boolean enabled = true;

        /**
         * 默认 5 分钟。低于 1 分钟只是把同一批数字重复 5 倍，日志里反而更难看出变化；
         * 而且这个任务和采集共用一个 4 线程调度池。
         */
        private long intervalMs = 300_000;
    }
}
