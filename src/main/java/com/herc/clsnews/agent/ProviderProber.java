package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 渠道能力探针：发一次最小请求，问模型「能不能调工具」。
 *
 * <p>它是一次**裸 HTTP 调用**，与问答客户端无关：走 {@code OpenAiChatModel} 也好、
 * 走别的实现也好，「这个渠道到底认不认 {@code tools} 字段」是渠道的属性，不是客户端的。
 * 之前这段代码长在手写 HTTP 客户端 {@code DeepSeekResearchLlm} 里，删掉那个类时一起搬出来 ——
 * 探针不该跟着某个实现一起被删。
 *
 * <p>三态是刻意的：{@code true} 明确支持、{@code false} 明确拒绝、{@code null} 没法确认
 * （200 但模型就是不调工具）。把 {@code null} 判成 {@code false} 会让人误以为渠道坏了。
 */
@Component
@Slf4j
public class ProviderProber {

    private static final String PROBE_TOOL = """
            {"type":"function","function":{"name":"echo",
             "description":"把 text 原样返回。仅用于连通性探测。",
             "parameters":{"type":"object","properties":{"text":{"type":"string"}},
             "required":["text"],"additionalProperties":false}}}""";

    private static final ObjectMapper PROBE_MAPPER = new ObjectMapper();

    /** 探针自己的超时：它要的是「通不通」，不是「答得好不好」 */
    private static final long MAX_PROBE_MS = 20_000;

    private final ObjectMapper mapper;
    private final HttpClient http;
    private final LlmProfile profile;
    private final String apiKey;
    private final String baseUrl;
    private final String model;

    private volatile ProviderProbe lastProbe = ProviderProbe.never();

    public ProviderProber(ObjectMapper mapper, LlmProfile profile) {
        this.mapper = mapper;
        this.profile = profile;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        this.model = profile.model();
        this.baseUrl = profile.baseUrl();
        this.apiKey = profile.apiKey();
    }

    public ProviderProbe lastProbe() {
        return lastProbe;
    }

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

            long timeout = Math.min(profile.timeoutMs(), MAX_PROBE_MS);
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
        if (!profile.probeOnStart()) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            ProviderProbe p = probeTools();
            if (p.ok() && Boolean.FALSE.equals(p.toolsSupported())) {
                log.error("启动探针发现该渠道不支持 function calling，自由提问将不可用：{}", p.note());
            }
        });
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
