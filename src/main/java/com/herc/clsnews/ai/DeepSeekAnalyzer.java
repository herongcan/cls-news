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
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

@Component
@Slf4j
public class DeepSeekAnalyzer implements Analyzer {

    /** 配置里用这个名字切到 DeepSeek（及其他 OpenAI 兼容端点）。 */
    public static final String ID = "deepseek";

    private static final String PROMPT_RESOURCE = "prompts/analyze-news.md";
    private static final Set<String> DIRECTIONS = Set.of("bullish", "neutral", "bearish");
    private static final int MAX_ATTEMPTS = 2;
    // 连接类失败（连不上/连接超时）立即重试，只有 5xx 这类服务端问题才等一会儿
    private static final long RETRY_BACKOFF_MS = 500;

    private final AppProps props;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final PromptTemplate prompt;
    private final AiMetrics metrics;
    // 流式响应拿到响应头后 HttpRequest.timeout 就不再管了：读一半卡住必须自己关流，
    // 否则分析线程一直挂着，前面的兜底超时也白做
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "analysis-stream-timeout");
        t.setDaemon(true);
        return t;
    });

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
                .connectTimeout(Duration.ofSeconds(2))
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
        String payload = buildPayload(cfg, prompt.system(), prompt.render(news), false);

        HttpResponse<String> resp = null;
        Exception last = null;
        boolean connectFailure = false;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            connectFailure = false;
            java.util.concurrent.CompletableFuture<HttpResponse<String>> future = null;
            // 停表在 finally：超时那一次也要以真实耗时进总数，否则调 timeout-ms 时
            // 最想看的那部分恰好被漏掉。两次尝试之间的退避不计入 —— 那是等待，不是调用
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
                connectFailure = isConnectFailure(cause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } finally {
                metrics.end(sample, AiMetrics.OP_ANALYSIS);
            }
            if (attempt < MAX_ATTEMPTS) {
                long backoff = connectFailure ? 0 : RETRY_BACKOFF_MS;
                log.warn("第 {} 次调用失败（{}），{}", attempt, last.getMessage(),
                        backoff == 0 ? "立即重试" : "0.5 秒后重试");
                if (backoff > 0) {
                    Thread.sleep(backoff);
                }
            }
        }
        if (resp == null || resp.statusCode() != 200) {
            throw last != null ? last : new IllegalStateException("调用 DeepSeek 失败");
        }

        return parse(resp.body(), cfg.getModel(), news);
    }

    /**
     * 流式版：请求带 stream=true，模型每吐一段正文就回调 onDelta，读完后校验并落成结构化结论。
     *
     * <p>只转 delta.content（推理过程 reasoning_content 不进正文）：页面要的是结论边写边出，
     * 不是把思考链摊给用户；而且思考帧可能几十上百条，转发只是白白加宽 SSE。
     */
    @Override
    public AnalysisResult analyze(News news, Consumer<String> onDelta) throws Exception {
        if (apiKey == null) {
            throw new IllegalStateException("DeepSeek key 未配置，无法分析（采集正常）");
        }
        AppProps.Analysis cfg = props.getAnalysis();
        String payload = buildPayload(cfg, prompt.system(), prompt.render(news), true);

        Exception last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            boolean connectFailure = false;
            InputStream in = null;
            java.util.concurrent.ScheduledFuture<?> guard = null;
            java.util.concurrent.CompletableFuture<HttpResponse<InputStream>> future = null;
            Streamed out = new Streamed();
            Timer.Sample sample = metrics.start();
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(trimSlash(cfg.getBaseUrl()) + "/chat/completions"))
                        .timeout(Duration.ofMillis(cfg.getTimeoutMs()))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                        .build();

                future = http.sendAsync(req, HttpResponse.BodyHandlers.ofInputStream());
                HttpResponse<InputStream> resp =
                        future.get(cfg.getTimeoutMs() + 5_000L, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (resp.statusCode() != 200) {
                    String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
                    resp.body().close();
                    // 4xx 重试没有意义（key 错、余额不足、参数错），5xx 才重试一次
                    if (resp.statusCode() < 500) {
                        throw new IllegalStateException(describe(resp.statusCode(), err));
                    }
                    last = new IllegalStateException(describe(resp.statusCode(), err));
                } else {
                    in = resp.body();
                    final InputStream toClose = in;
                    guard = watchdog.schedule(() -> {
                        out.timedOut = true;
                        try {
                            toClose.close();
                        } catch (Exception ignored) {
                            // 关流失败也拦不住：读端总会在超时后被 emitter 结束，这里只是尽力止损
                        }
                    }, cfg.getTimeoutMs(), java.util.concurrent.TimeUnit.MILLISECONDS);

                    readStream(in, out, onDelta);
                    if (out.timedOut) {
                        throw new java.util.concurrent.TimeoutException();
                    }
                    return parseContent(out.content.toString(), out.finish,
                            out.model.isBlank() ? cfg.getModel() : out.model,
                            out.tokensIn, out.tokensOut, news);
                }
            } catch (java.util.concurrent.TimeoutException e) {
                if (future != null) {
                    future.cancel(true);
                }
                last = new IllegalStateException("调用 DeepSeek 超时（" + cfg.getTimeoutMs() + "ms 未返回）");
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                last = cause instanceof Exception ex ? ex : new IllegalStateException(cause);
                connectFailure = isConnectFailure(cause);
            } catch (java.io.IOException e) {
                last = out.timedOut
                        ? new IllegalStateException("调用 DeepSeek 超时（" + cfg.getTimeoutMs() + "ms 未返回）")
                        : e;
                connectFailure = !out.timedOut && isConnectFailure(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (IllegalStateException e) {
                // 4xx 和 parseContent 的校验失败不重试：再调一次结果一样，还多烧一次钱
                throw e;
            } finally {
                if (guard != null) {
                    guard.cancel(false);
                }
                if (in != null) {
                    try {
                        in.close();
                    } catch (Exception ignored) {
                        // 已经结束或已断开，关不掉不是新问题
                    }
                }
                metrics.end(sample, AiMetrics.OP_ANALYSIS);
            }
            if (out.emitted) {
                // 半截内容已经推给页面了：重试会让用户看到两段拼起来的话
                throw last != null ? last : new IllegalStateException("调用 DeepSeek 失败");
            }
            if (attempt < MAX_ATTEMPTS) {
                long backoff = connectFailure ? 0 : RETRY_BACKOFF_MS;
                log.warn("第 {} 次调用失败（{}），{}", attempt, last.getMessage(),
                        backoff == 0 ? "立即重试" : "0.5 秒后重试");
                if (backoff > 0) {
                    Thread.sleep(backoff);
                }
            }
        }
        throw last != null ? last : new IllegalStateException("调用 DeepSeek 失败");
    }

    private void readStream(InputStream in, Streamed out, Consumer<String> onDelta) throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(data)) {
                    return;
                }
                JsonNode chunk = mapper.readTree(data);
                if (chunk.path("model").isTextual()) {
                    out.model = chunk.path("model").asText();
                }
                JsonNode usage = chunk.path("usage");
                if (usage.isObject()) {
                    out.tokensIn = usage.path("prompt_tokens").asLong(0);
                    out.tokensOut = usage.path("completion_tokens").asLong(0);
                }
                JsonNode choice = chunk.path("choices").path(0);
                JsonNode finishNode = choice.path("finish_reason");
                if (finishNode.isTextual() && !finishNode.asText().isEmpty()) {
                    out.finish = finishNode.asText();
                }
                // content 在思考帧里是 null：必须判 isTextual，NullNode.asText("") 不一定给空串
                JsonNode deltaNode = choice.path("delta").path("content");
                if (deltaNode.isTextual() && !deltaNode.asText().isEmpty()) {
                    String delta = deltaNode.asText();
                    out.content.append(delta);
                    out.emitted = true;
                    if (onDelta != null) {
                        onDelta.accept(delta);
                    }
                }
            }
        }
    }

    private static final class Streamed {
        final StringBuilder content = new StringBuilder();
        String model = "";
        String finish = "";
        long tokensIn;
        long tokensOut;
        boolean emitted;
        volatile boolean timedOut;
    }

    @PreDestroy
    void shutdown() {
        watchdog.shutdownNow();
    }

    private String buildPayload(AppProps.Analysis cfg, String system, String user, boolean stream)
            throws Exception {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", cfg.getModel());
        body.put("temperature", cfg.getTemperature());
        body.put("max_tokens", cfg.getMaxTokens());
        // 强制 JSON 输出：不加这个，模型偶尔会在 JSON 前后写一句「好的，分析如下」
        body.putObject("response_format").put("type", "json_object");
        if (stream) {
            body.put("stream", true);
            // 流式默认不回 usage；不带这个最后就没有 token 数，账本和 /api/status 会少记
            body.putObject("stream_options").put("include_usage", true);
        }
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
        String model = root.path("model").asText(fallbackModel);
        JsonNode choice = root.path("choices").path(0);
        return parseContent(choice.path("message").path("content").asText(""),
                choice.path("finish_reason").asText(""), model, in, out, news);
    }

    private AnalysisResult parseContent(String content, String finish, String model,
                                        long in, long out, News news) throws Exception {
        calls.incrementAndGet();
        tokensIn.addAndGet(in);
        tokensOut.addAndGet(out);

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

    private static boolean isConnectFailure(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof java.net.http.HttpConnectTimeoutException
                    || c instanceof java.net.ConnectException
                    || c instanceof java.nio.channels.UnresolvedAddressException) {
                return true;
            }
        }
        return false;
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
