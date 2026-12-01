package com.herc.clsnews.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.herc.clsnews.classify.StockCodes;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.metrics.AiMetrics;
import com.herc.clsnews.model.News;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

@Component
@Slf4j
public class DeepSeekAnalyzer implements Analyzer {

    /** 配置里用这个名字切到 DeepSeek（及其他 OpenAI 兼容端点）。 */
    public static final String ID = "deepseek";

    private static final String PROMPT_RESOURCE = "prompts/analyze-news.md";
    private static final Set<String> DIRECTIONS = Set.of("bullish", "neutral", "bearish");
    private static final int MAX_ATTEMPTS = 2;

    private final AppProps props;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final PromptTemplate prompt;
    private final AiMetrics metrics;

    private final String apiKey;
    private final String keySource;

    private final AtomicLong calls = new AtomicLong();
    private final AtomicLong tokensIn = new AtomicLong();
    private final AtomicLong tokensOut = new AtomicLong();

    public DeepSeekAnalyzer(AppProps props, ObjectMapper mapper, LlmKey llmKey, Clock clock,
                            AiMetrics metrics) {
        this.props = props;
        this.mapper = mapper;
        this.metrics = metrics;
        this.prompt = PromptTemplate.load(PROMPT_RESOURCE, clock);
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        AppProps.Analysis cfg = props.getAnalysis();

        // 找不到 key 时不抛异常，降级成「分析不可用，采集照常」。
        // 这是部署时最容易犯的错（.env 忘了填、填错、挂卷没生效），如果让它把关整个 context，
        // 结果是容器反复重启、连新闻都看不了 —— 而采集才是这个工具的本体，分析只是增强。
        // 快速失败在这里是错的：一行日志比一个起不来的服务有用得多。
        //
        // key 不在本类解析：LlmKey 启动时已经解析过一次，和自由问答拿到的是同一个结果。
        // 各解析一次的老写法会让"只配了 agent 那份"变成"问答好、分析没 key"，而两处代码看起来都对。
        LlmCredential.Resolved resolved = llmKey.forBaseUrl(cfg.getBaseUrl());
        String key = resolved == null ? null : resolved.value();
        this.keySource = resolved == null ? "未配置" : resolved.source();
        this.apiKey = key;
        // 这里不打印「就绪/不可用」：装配点 Analyzers 负责宣布选了谁、能不能用。
        // 每个实现各自播报时，provider=stub 的部署里也会冒出「DeepSeekAnalyzer 就绪」，
        // 看起来像两个 provider 同时生效。
    }

    @Override
    public AnalysisResult analyze(News news) throws Exception {
        if (apiKey == null) {
            throw new IllegalStateException("DeepSeek key 未配置，无法分析（采集正常）");
        }
        AppProps.Analysis cfg = props.getAnalysis();
        String payload = buildPayload(cfg, prompt.system(), prompt.render(news));

        HttpResponse<String> resp = null;
        Exception last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            java.util.concurrent.CompletableFuture<HttpResponse<String>> future = null;
            // 停表在 finally：超时那一次也要以真实耗时进总数，否则调 timeout-ms 时
            // 最想看的那部分恰好被漏掉。两次尝试之间那 1.5 秒退避不计入 —— 那是等待，不是调用
            Timer.Sample sample = metrics.start();
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(trimSlash(cfg.getBaseUrl()) + "/chat/completions"))
                        .timeout(Duration.ofMillis(cfg.getTimeoutMs()))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();

                // 用 sendAsync + 自己 get(timeout) 而不是 send()：
                // 实测机器休眠时，HttpRequest.timeout 可能失效，send() 会永久挂住，
                // 进而把整个调度线程拖死（采集也一起停）。这里加一道外层的硬超时兜底，
                // 超时就 cancel 掉底层请求，保证这个线程一定会被放回来。
                future = http.sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                resp = future.get(cfg.getTimeoutMs() + 5_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (resp.statusCode() == 200) {
                    break;
                }
                // 4xx 重试没有意义（key 错、余额不足、参数错），5xx 才重试一次
                if (resp.statusCode() < 500) {
                    throw new IllegalStateException(describe(resp.statusCode(), resp.body()));
                }
                last = new IllegalStateException(describe(resp.statusCode(), resp.body()));
            } catch (java.util.concurrent.TimeoutException e) {
                if (future != null) {
                    future.cancel(true);
                }
                last = new IllegalStateException("调用 DeepSeek 超时（" + cfg.getTimeoutMs() + "ms 未返回）");
            } catch (java.util.concurrent.ExecutionException e) {
                // 网络异常被 CompletableFuture 包了一层，取 cause 才是真实原因
                Throwable cause = e.getCause() == null ? e : e.getCause();
                last = cause instanceof Exception ex ? ex : new IllegalStateException(cause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } finally {
                metrics.end(sample, AiMetrics.OP_ANALYSIS);
            }
            if (attempt < MAX_ATTEMPTS) {
                log.warn("第 {} 次调用失败（{}），1.5 秒后重试", attempt, last.getMessage());
                Thread.sleep(1_500);
            }
        }
        if (resp == null || resp.statusCode() != 200) {
            throw last != null ? last : new IllegalStateException("调用 DeepSeek 失败");
        }

        return parse(resp.body(), cfg.getModel(), news);
    }

    private String buildPayload(AppProps.Analysis cfg, String system, String user) throws Exception {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", cfg.getModel());
        body.put("temperature", cfg.getTemperature());
        body.put("max_tokens", cfg.getMaxTokens());
        // 强制 JSON 输出：不加这个，模型偶尔会在 JSON 前后写一句「好的，分析如下」
        body.putObject("response_format").put("type", "json_object");
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user);
        return mapper.writeValueAsString(body);
    }

    private AnalysisResult parse(String responseBody, String fallbackModel, News news) throws Exception {
        JsonNode root = mapper.readTree(responseBody);
        JsonNode usage = root.path("usage");
        long in = usage.path("prompt_tokens").asLong(0);
        long out = usage.path("completion_tokens").asLong(0);
        calls.incrementAndGet();
        tokensIn.addAndGet(in);
        tokensOut.addAndGet(out);

        String model = root.path("model").asText(fallbackModel);
        JsonNode choice = root.path("choices").path(0);
        String finish = choice.path("finish_reason").asText("");
        String content = choice.path("message").path("content").asText("");
        if (content.isBlank()) {
            // 常见原因：max_tokens 被推理过程吃光，一个字都没留给正文
            throw new IllegalStateException("模型返回了空内容（finish_reason=" + finish
                    + "，completion_tokens=" + out + "），调大 app.analysis.max-tokens");
        }
        if ("length".equals(finish)) {
            throw new IllegalStateException("输出被 max_tokens 截断（" + out
                    + " tokens），JSON 不完整，调大 app.analysis.max-tokens");
        }

        JsonNode j;
        try {
            j = mapper.readTree(stripFence(content));
        } catch (Exception e) {
            throw new IllegalStateException("返回内容不是合法 JSON：" + clip(content, 160), e);
        }

        AnalysisResult r = normalize(j, model, sourceCodes(news.stocksJson()));
        // 「分析完成」由链路层（AnalysisRunner）打一行带 id 的 INFO；这里只说模型侧的用量，
        // 两条链路各打一次「分析完成」时，同一件事会出现两行，排查时分不清谁是谁
        log.debug("模型返回 model={} sentiment={} conf={} tokens={}+{}", model, r.sentiment(),
                r.confidence(), in, out);
        return r;
    }

    private String stripFence(String s) {
        String t = s.trim();
        if (t.startsWith("```")) {
            int firstLine = t.indexOf('\n');
            if (firstLine > 0) {
                t = t.substring(firstLine + 1);
            }
            int end = t.lastIndexOf("```");
            if (end >= 0) {
                t = t.substring(0, end);
            }
        }
        return t.trim();
    }

    private AnalysisResult normalize(JsonNode j, String model, Map<String, String> sourceCodes) {
        String sentiment = j.path("sentiment").asText("").toLowerCase(Locale.ROOT);
        if (!DIRECTIONS.contains(sentiment)) {
            log.warn("sentiment 非法值 [{}]，按 neutral 处理", sentiment);
            sentiment = "neutral";
        }

        double confidence = j.path("confidence").asDouble(0.5);
        confidence = Math.max(0, Math.min(1, confidence));
        confidence = Math.round(confidence * 100) / 100.0;
        // 这里原本有个「confidence < 0.5 一律降 neutral」的兜底，和提示词第 3 条互相强化：
        // 模型倾向报低置信 → 全被压成中性 → 摘要只剩「信息不足」。
        // 方向判断归模型，置信度只表达把握大小，不再改写结论。

        // 提示词要求 40 字以内，但模型经常写到 60~80 字。这里给到 100 是为了不被截成半句
        //（实测「…对离岸架构避税的吸引」这种断头话，比长一点难看得多）
        String summary = clip(j.path("summary").asText(""), 100);
        if (summary.isBlank()) {
            // 不再兜底成「信息不足」：那是没有信息量的模板话，还会污染评测统计
            log.warn("模型没给 summary，结论 [{}]", sentiment);
        }

        String inference = clip(j.path("inference").asText(""), 120);

        List<String> sectors = new ArrayList<>();
        for (JsonNode s : j.path("sectors")) {
            String v = clip(s.asText(""), 12);
            if (!v.isBlank() && !sectors.contains(v)) {
                sectors.add(v);
            }
            if (sectors.size() >= 6) {
                break;
            }
        }

        List<AnalysisResult.StockImpact> stocks = new ArrayList<>();
        for (JsonNode s : j.path("stocks")) {
            String rawCode = clip(s.path("code").asText(""), 20);
            String name = clip(s.path("name").asText(""), 20);
            if (rawCode.isBlank() && name.isBlank()) {
                continue;
            }

            // 代码前缀比模型自报的 market 可靠（「market 写美股、代码却是 sh600362」实测出现过）
            String byCode = StockCodes.marketOf("", rawCode);
            String market = byCode.isBlank() ? StockCodes.marketOf(s.path("market").asText(""), "") : byCode;
            String code = StockCodes.canonical(market, rawCode);
            if (code.isBlank() && !rawCode.isBlank()) {
                log.debug("丢弃非法代码 [{}]（{}）", rawCode, name);
            }

            // 模型会编股票代码（实测把新易盛写成 sz300500，真值是 sz300502）。
            // 财联社原文的 stock_list 带权威代码，名字对得上就以来源为准。
            String truth = sourceCodes.get(name);
            if (truth != null && !truth.equalsIgnoreCase(code)) {
                if (!code.isBlank()) {
                    log.debug("股票代码纠正 {}：模型给 {}，来源为 {}", name, code, truth);
                }
                code = truth.toLowerCase(Locale.ROOT);
                market = StockCodes.A_SHARE;
            }
            if (code.isBlank() && name.isBlank()) {
                continue;
            }

            String impact = s.path("impact").asText("").toLowerCase(Locale.ROOT);
            if (!DIRECTIONS.contains(impact)) {
                impact = "neutral";
            }
            stocks.add(new AnalysisResult.StockImpact(market, code, name, impact,
                    clip(s.path("reason").asText(""), 60)));
            if (stocks.size() >= 8) {
                break;
            }
        }
        return new AnalysisResult(sentiment, confidence, summary, inference, sectors, stocks, model);
    }

    /**
     * 解析原文的 stock_list（JSON 字符串在 {@code news.stocksJson()} 里）。
     *
     * <p>只有「解析」留在这里：它是接口格式，跟代码规则无关。规则本身在
     * {@link StockCodes#byName}，那边有独立测试。
     */
    private Map<String, String> sourceCodes(String stocksJson) {
        if (stocksJson == null || stocksJson.isBlank() || "[]".equals(stocksJson)) {
            return Map.of();
        }
        try {
            return StockCodes.byName(mapper.readTree(stocksJson));
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String describe(int status, String body) {
        return switch (status) {
            case 401 -> "DeepSeek key 无效（401）：检查 app.analysis.api-key、环境变量 DEEPSEEK_API_KEY "
                    + "或 ~/.codex/auth.json";
            case 402 -> "DeepSeek 余额不足（402），去控制台充值后再开分析";
            case 403 -> "DeepSeek 拒绝访问（403）：key 没有该模型权限";
            case 404 -> "接口路径不对（404），检查 app.analysis.base-url";
            case 429 -> "触发限流（429）：把 analysis.daily-cap 调小，或稍后重试";
            default -> "DeepSeek 返回 HTTP " + status + "：" + clip(body, 200);
        };
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String modelName() {
        return props.getAnalysis().getModel();
    }

    @Override
    public boolean requiresKey() {
        return true;
    }

    @Override
    public String describe() {
        return "model=" + modelName() + " baseUrl=" + props.getAnalysis().getBaseUrl()
                + " key=" + (apiKey == null ? "未配置" : LlmCredential.mask(apiKey) + "（来自 " + keySource + "）");
    }

    @Override
    public boolean ready() {
        return apiKey != null;
    }

    @Override
    public String usage() {
        return "calls=" + calls.get() + " tokens=" + (tokensIn.get() + tokensOut.get());
    }

    private static String trimSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}
