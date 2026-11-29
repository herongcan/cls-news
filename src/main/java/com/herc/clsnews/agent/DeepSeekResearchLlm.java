package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.herc.clsnews.ai.LlmCredential;
import com.herc.clsnews.ai.LlmKey;
import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

@Component
public class DeepSeekResearchLlm implements ResearchLlm {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekResearchLlm.class);

    private static final String PROBE_TOOL = """
            {"type":"function","function":{"name":"echo",
             "description":"把 text 原样返回。仅用于连通性探测。",
             "parameters":{"type":"object","properties":{"text":{"type":"string"}},
             "required":["text"],"additionalProperties":false}}}""";

    private static final ObjectMapper PROBE_MAPPER = new ObjectMapper();

    private final AppProps props;
    private final ObjectMapper mapper;
    private final HttpClient http;

    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final ProviderCaps caps;

    public DeepSeekResearchLlm(AppProps props, ObjectMapper mapper, LlmKey llmKey) {
        this.props = props;
        this.mapper = mapper;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        AppProps.Agent cfg = props.getAgent();
        AppProps.Analysis ana = props.getAnalysis();
        this.model = firstNonBlank(cfg.getModel(), ana.getModel(), "deepseek-flash");
        this.baseUrl = firstNonBlank(cfg.getBaseUrl(), ana.getBaseUrl(), "https://api.deepseek.com");

        LlmCredential.Resolved cred = llmKey.forBaseUrl(this.baseUrl);
        this.apiKey = cred == null ? null : cred.value();
        this.caps = ProviderCaps.from(cfg);

        if (this.apiKey == null) {
            log.error("自由提问不可用（采集照常）：base-url={} 没有可用的 key", this.baseUrl);
        } else {
            log.info("自由提问模型就绪：model={} baseUrl={} key={}… · {}", this.model, this.baseUrl,
                    LlmCredential.mask(this.apiKey), caps.describe());
        }
    }

    @Override
    public Turn chat(List<Message> messages, JsonNode tools) throws Exception {
        return chat(messages, tools, chunk -> { });
    }

    @Override
    public Turn chat(List<Message> messages, JsonNode tools, Consumer<String> onDelta) throws Exception {
        if (apiKey == null) {
            throw new IllegalStateException("API key 未配置，无法自由提问");
        }
        // provider 若拒绝 stream_options（少数中转站只认 OpenAI 最小字段集），
        // 去掉它重试一次。只在「还没吐过任何增量」时重试，否则会重复输出半段正文。
        boolean[] emitted = {false};
        Consumer<String> tap = chunk -> {
            emitted[0] = true;
            onDelta.accept(chunk);
        };
        try {
            return roundTrip(messages, tools, tap, true);
        } catch (IllegalStateException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            if (!emitted[0] && msg.contains("stream_options")) {
                log.warn("provider 不认 stream_options，去掉后重试：{}", msg);
                return roundTrip(messages, tools, tap, false);
            }
            throw e;
        }
    }

    private Turn roundTrip(List<Message> messages, JsonNode tools,
                           Consumer<String> onDelta, boolean withUsage) throws Exception {
        AppProps.Agent cfg = props.getAgent();
        boolean stream = caps.supportsStream();
        String payload = buildPayload(cfg, messages, tools, stream && withUsage);
        long started = System.currentTimeMillis();

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(trimSlash(baseUrl) + "/chat/completions"))
                .timeout(Duration.ofMillis(cfg.getTimeoutMs()))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();

        // 渠道声明不支持流式（app.agent.supports-stream=false）时走整包：
        // 功能完全一样，只是正文一次性到、界面上没有逐字效果。这里不硬开流 ——
        // 对端要么 400，要么给你一整坨非 SSE 文本，readStream 会一行都解析不出来
        if (!stream) {
            HttpResponse<String> whole = http
                    .sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                    .get(cfg.getTimeoutMs() + 5_000L, TimeUnit.MILLISECONDS);
            if (whole.statusCode() != 200) {
                throw new IllegalStateException(describe(whole.statusCode(), whole.body()));
            }
            return parseWhole(whole.body(), started, onDelta);
        }

        // 仍然用 sendAsync + 自己 get：这一层只等「响应头 + 建立流」，最长就是一次 prefill 的时间。
        // 机器休眠时 HttpRequest.timeout 可能不生效，所以外面再套一层硬超时
        HttpResponse<InputStream> resp = http
                .sendAsync(req, HttpResponse.BodyHandlers.ofInputStream())
                .get(cfg.getTimeoutMs() + 5_000L, TimeUnit.MILLISECONDS);

        if (resp.statusCode() != 200) {
            throw new IllegalStateException(describe(resp.statusCode(), readAll(resp.body())));
        }
        return readStream(resp.body(), cfg, started, onDelta);
    }

    private Turn parseWhole(String body, long started, Consumer<String> onDelta) throws Exception {
        JsonNode root = mapper.readTree(body);
        JsonNode usage = root.path("usage");
        int in = usage.path("prompt_tokens").asInt(0);
        int out = usage.path("completion_tokens").asInt(0);

        JsonNode message = root.path("choices").path(0).path("message");
        String content = message.path("content").asText("");
        if (!content.isEmpty()) {
            onDelta.accept(content);
        }

        List<ToolCall> calls = new ArrayList<>();
        for (JsonNode tc : message.path("tool_calls")) {
            String name = tc.path("function").path("name").asText("");
            if (!name.isBlank()) {
                calls.add(new ToolCall(tc.path("id").asText(""), name,
                        tc.path("function").path("arguments").asText("")));
            }
        }

        // 与 readStream 同一条兜底：没有 usage 就按字数估，否则耗时统计会失真
        if (out == 0 && !content.isEmpty()) {
            out = Math.max(1, content.length() * 2 / 3);
            log.warn("非流式响应没有 usage，输出 token 按字数估算：{}（in={}）", out, in);
        }
        if (content.isEmpty() && calls.isEmpty()) {
            log.warn("自由提问返回空内容（非流式，in={} out={}）", in, out);
        }
        return new Turn(content, calls, in, out, System.currentTimeMillis() - started);
    }

    private Turn readStream(InputStream raw, AppProps.Agent cfg,
                            long started, Consumer<String> onDelta) throws Exception {
        StringBuilder content = new StringBuilder();
        Map<Integer, StringBuilder> args = new TreeMap<>();
        Map<Integer, String> names = new HashMap<>();
        Map<Integer, String> ids = new HashMap<>();
        int in = 0;
        int out = 0;
        int broken = 0;
        long deadline = started + cfg.getTimeoutMs() + 5_000L;

        try (BufferedReader br = new BufferedReader(new InputStreamReader(raw, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("模型流式响应超时（超过 " + cfg.getTimeoutMs() + "ms）");
                }
                // 空行是帧分隔；":" 开头是心跳注释；event:/id: 等字段这里都不用
                if (line.isEmpty() || line.charAt(0) == ':') {
                    continue;
                }
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(data)) {
                    break;
                }

                JsonNode node;
                try {
                    node = mapper.readTree(data);
                } catch (Exception e) {
                    // 半行 JSON（对端按行切断了对象）不该让整次回答作废，记一次继续读
                    if (broken++ < 3) {
                        log.warn("自由提问跳过无法解析的流分片（{}）：{}", e.getMessage(), clip(data, 120));
                    }
                    continue;
                }

                JsonNode usage = node.path("usage");
                if (usage.isObject()) {
                    in = usage.path("prompt_tokens").asInt(in);
                    out = usage.path("completion_tokens").asInt(out);
                }

                JsonNode choices = node.path("choices");
                if (!choices.isArray() || choices.isEmpty()) {
                    continue;   // 只带 usage 的收尾 chunk
                }
                JsonNode delta = choices.get(0).path("delta");

                // 正文：只有字符串才算。reasoning_content 一律不碰 —— 那是思考，不该给用户看
                JsonNode c = delta.path("content");
                if (c.isTextual() && !c.asText().isEmpty()) {
                    content.append(c.asText());
                    onDelta.accept(c.asText());
                }

                JsonNode tcs = delta.path("tool_calls");
                if (tcs.isArray()) {
                    for (JsonNode tc : tcs) {
                        int idx = tc.path("index").asInt(0);
                        String id = tc.path("id").asText("");
                        if (!id.isEmpty()) {
                            ids.putIfAbsent(idx, id);
                        }
                        JsonNode fn = tc.path("function");
                        String name = fn.path("name").asText("");
                        if (!name.isEmpty()) {
                            names.putIfAbsent(idx, name);
                        }
                        JsonNode a = fn.path("arguments");
                        if (a.isTextual()) {
                            args.computeIfAbsent(idx, k -> new StringBuilder()).append(a.asText());
                        }
                    }
                }
            }
        }

        List<ToolCall> calls = new ArrayList<>(args.size());
        for (Map.Entry<Integer, StringBuilder> e : args.entrySet()) {
            String name = names.get(e.getKey());
            if (name == null || name.isBlank()) {
                continue;
            }
            String id = ids.getOrDefault(e.getKey(), "call_" + e.getKey());
            calls.add(new ToolCall(id, name, e.getValue().toString()));
        }

        // 没开 include_usage 的渠道会在最后补一个带 usage 的 chunk —— 多数如此，
        // 但老的 /v1/chat/completions 兼容实现可能一概不给。给 0 会让「输出 token 决定耗时」
        // 那条统计失真，所以退化成按字数估（中文约 1 token / 1.5 字），并在日志里标出来
        if (out == 0 && content.length() > 0) {
            out = Math.max(1, content.length() * 2 / 3);
            log.warn("流式响应没有 usage，输出 token 按字数估算：{}（in={}）", out, in);
        }

        long latency = System.currentTimeMillis() - started;
        if (content.length() == 0 && calls.isEmpty()) {
            log.warn("自由提问返回空内容（in={} out={}），可能思考吃光了 max_tokens", in, out);
        }
        return new Turn(content.toString(), calls, in, out, latency);
    }

    private String readAll(InputStream raw) {
        try (InputStream in = raw) {
            return new String(in.readNBytes(4096), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public boolean ready() {
        return apiKey != null;
    }

    @Override
    public String modelName() {
        return model;
    }

    private volatile ProviderProbe lastProbe = ProviderProbe.never();

    @Override
    public ProviderProbe lastProbe() {
        return lastProbe;
    }

    @Override
    public ProviderProbe probeTools() {
        if (apiKey == null) {
            // 没 key 不是「不支持工具」，是压根没跑起来：两种失败必须分开，否则排查方向就错了
            ProviderProbe p = ProviderProbe.failed(model, 0, "没有可用的 API key");
            lastProbe = p;
            return p;
        }
        long started = System.currentTimeMillis();
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", model);
            body.put("temperature", 0);
            body.put("max_tokens", 64);
            ObjectNode msg = body.putArray("messages").addObject();
            msg.put("role", "user");
            msg.put("content", "请调用 echo 工具，text 参数填 ping。只调用，不要解释。");
            body.putArray("tools").add(mapper.readTree(PROBE_TOOL));

            AppProps.Agent cfg = props.getAgent();
            // 探针自己的超时：比正常生成短得多。它要的是「通不通」，不是「答得好不好」，
            // 卡 60 秒只会让人以为服务挂了
            long timeout = Math.min(cfg.getTimeoutMs(), 20_000);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(trimSlash(baseUrl) + "/chat/completions"))
                    .timeout(Duration.ofMillis(timeout))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = http
                    .sendAsync(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                    .get(timeout + 3_000L, TimeUnit.MILLISECONDS);
            long latency = System.currentTimeMillis() - started;
            String text = resp.body() == null ? "" : resp.body();

            ProviderProbe p = interpret(resp.statusCode(), text, latency, model);
            lastProbe = p;
            log.info("渠道探针：ok={} tools={} {}ms · {}", p.ok(), p.toolsSupported(), p.latencyMs(), p.note());
            return p;
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - started;
            ProviderProbe p = ProviderProbe.failed(model, latency, "请求失败：" + e.getMessage());
            lastProbe = p;
            log.warn("渠道探针失败：{}", e.getMessage());
            return p;
        }
    }

    static ProviderProbe interpret(int status, String body, long latency, String model) {
        String text = body == null ? "" : body;
        if (status == 200) {
            try {
                JsonNode msg = PROBE_MAPPER.readTree(text).path("choices").path(0).path("message");
                JsonNode calls = msg.path("tool_calls");
                boolean hasCalls = calls.isArray() && !calls.isEmpty();
                if (hasCalls) {
                    return ProviderProbe.done(model, latency, Boolean.TRUE,
                            "模型返回了 tool_calls，function calling 可用");
                }
                // 200 但没调工具：小模型经常不听话，这不等于不支持。三态留 null，别误判
                return ProviderProbe.done(model, latency, null,
                        "模型直接说话、没有调工具，无法确认是否支持（换个大点的模型再探，或用真实问题验）");
            } catch (Exception e) {
                return ProviderProbe.failed(model, latency, "响应不是合法 JSON：" + clip(text, 200));
            }
        }
        String low = text.toLowerCase(java.util.Locale.ROOT);
        boolean blamesTools = low.contains("tool") || low.contains("function");
        if (blamesTools) {
            return ProviderProbe.rejected(model, latency,
                    "HTTP " + status + " 明确拒绝 tools：" + clip(text, 200));
        }
        return ProviderProbe.failed(model, latency, "HTTP " + status + "：" + clip(text, 200));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void probeOnStartup() {
        if (!props.getAgent().isProbeOnStart()) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            ProviderProbe p = probeTools();
            if (p.ok() && Boolean.FALSE.equals(p.toolsSupported())) {
                log.error("启动探针发现该渠道不支持 function calling，自由提问将不可用：{}", p.note());
            }
        });
    }

    // ---------------------------------------------------------------- 内部

    private String buildPayload(AppProps.Agent cfg, List<Message> messages,
                                JsonNode tools, boolean withUsage) throws Exception {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.put("temperature", cfg.getTemperature());
        body.put("max_tokens", cfg.getMaxTokensOut());
        // 正文要逐字到前端，就必须开流。不开的话 sendAsync 会把整个 body 读完才返回，
        // 前面所有工具步骤都推完了，正文还是只在最后「啪」一下出现。
        // 渠道明确不支持流式时不写这个字段 —— 写了它要么 400，要么回非 SSE 的文本
        if (caps.supportsStream()) {
            body.put("stream", true);
        }
        if (withUsage) {
            body.putObject("stream_options").put("include_usage", true);
        }
        // tools 为 null 时不带这个字段：收束轮就是靠「没有工具可调」把模型逼到正文上。
        // 传空数组在部分渠道会被当成「有工具但一个都不许用」，行为不如干脆不传稳定
        if (tools != null) {
            body.set("tools", tools);
        }

        ArrayNode msgs = body.putArray("messages");
        for (Message m : messages) {
            ObjectNode mn = msgs.addObject();
            mn.put("role", m.role());
            if (m.content() != null) {
                mn.put("content", m.content());
            }
            if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                ArrayNode tc = mn.putArray("tool_calls");
                for (ToolCall c : m.toolCalls()) {
                    ObjectNode cn = tc.addObject();
                    cn.put("id", c.id());
                    cn.put("type", "function");
                    ObjectNode fn = cn.putObject("function");
                    fn.put("name", c.name());
                    fn.put("arguments", c.arguments() == null ? "{}" : c.arguments());
                }
            }
            if (m.toolCallId() != null) {
                mn.put("tool_call_id", m.toolCallId());
            }
        }
        return mapper.writeValueAsString(body);
    }

    private String describe(int status, String body) {
        return switch (status) {
            case 401 -> "API key 无效（401）";
            case 402 -> "余额不足（402），去控制台充值后再试";
            case 403 -> "key 没有该模型权限（403）：" + model;
            case 404 -> "接口路径不对（404），检查 app.agent.base-url";
            case 429 -> "触发限流（429），稍后再试";
            default -> "模型返回 HTTP " + status + "：" + clip(body, 200);
        };
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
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
