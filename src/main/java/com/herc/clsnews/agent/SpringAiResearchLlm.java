package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.herc.clsnews.metrics.AiMetrics;
import io.micrometer.core.instrument.Timer;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

@Component
@Slf4j
public class SpringAiResearchLlm implements ResearchLlm {

    private final LlmProfile profile;
    private final ProviderCaps caps;
    private final String model;
    private final String baseUrl;
    private final OpenAiChatModel chatModel;
    private final AiMetrics metrics;

    public SpringAiResearchLlm(LlmProfile profile, AiMetrics metrics) {
        this.profile = profile;
        this.metrics = metrics;
        this.caps = profile.caps();
        // 「留空继承 analysis」的解析已经在 LlmProfile 里做完，这里只消费结果
        this.model = profile.model();
        this.baseUrl = profile.baseUrl();
        this.chatModel = profile.ready() ? build(profile.apiKey()) : null;
        announce(profile);
    }

    /**
     * 启动期说一次「能不能用、连的是谁」。
     *
     * <p>以前有两个实现可选，播报由路由器统管；现在只剩这一个实现，它自己说。
     * 缺 key 只给 WARN 并指回 {@code LlmKey} 那行 ERROR —— 那行知道三个取 key 的途径
     * 和排查提示，同一件事再来一条 ERROR 只会让人以为有两个独立故障。
     */
    private void announce(LlmProfile profile) {
        if (!profile.ready()) {
            // 自包含：provider=stub 时 LlmKey 那行说的是「不需要 key」，指过去反而让人对不上
            log.warn("自由问答（spring-ai）已装配，但 base-url={} 没有可用的 key"
                    + "（app.analysis.api-key 未配，或 provider=stub 时本来就不需要）；"
                    + "采集与单条分析照常", profile.baseUrl());
            return;
        }
        if (chatModel == null) {
            log.warn("自由问答（spring-ai）未就绪：key 已解析但 ChatModel 没建起来，自由提问会 503");
            return;
        }
        log.info("自由问答（spring-ai）就绪 · model={} baseUrl={} · {}",
                profile.model(), profile.baseUrl(), profile.caps().describe());
    }

    private OpenAiChatModel build(String apiKey) {
        int timeout = profile.timeoutMs();
        SimpleClientHttpRequestFactory sync = new SimpleClientHttpRequestFactory();
        sync.setConnectTimeout(5_000);
        sync.setReadTimeout(timeout);

        WebClient.Builder stream = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create()
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)
                        .responseTimeout(Duration.ofMillis(timeout))));

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(trimSlash(baseUrl))
                // 默认相对路径是 /v1/chat/completions，中转地址若已带 /v1 会拼成 /v1/v1
                .completionsPath("chat/completions")
                .apiKey(apiKey)
                .restClientBuilder(RestClient.builder().requestFactory(sync))
                .webClientBuilder(stream)
                .build();

        return OpenAiChatModel.builder()
                .openAiApi(api)
                // 默认 maxAttempts=10、退避 2s→3min：一次 429 会被放大成十次调用并计费
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
                .defaultOptions(options(null).build())
                .build();
    }

    @Override
    public Turn chat(List<Message> messages, JsonNode tools) throws Exception {
        return chat(messages, tools, chunk -> { });
    }

    @Override
    public Turn chat(List<Message> messages, JsonNode tools, Consumer<String> onDelta) throws Exception {
        if (chatModel == null) {
            throw new IllegalStateException("API key 未配置，无法自由提问");
        }
        Prompt prompt = new Prompt(toSpringMessages(messages), options(tools).build());
        long started = System.currentTimeMillis();
        // 一次 chat = 一次模型请求，流式也一样（计时覆盖到流读完，而不是首包到达）
        Timer.Sample sample = metrics.start();
        try {
            return caps.supportsStream()
                    ? streamOnce(prompt, started, onDelta)
                    : callOnce(prompt, started, onDelta);
        } catch (RuntimeException e) {
            throw new IllegalStateException(describe(e), e);
        } finally {
            metrics.end(sample, AiMetrics.OP_AGENT);
        }
    }

    private Turn streamOnce(Prompt prompt, long started, Consumer<String> onDelta) {
        StringBuilder content = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        int[] tokens = {0, 0};

        try (var chunks = chatModel.stream(prompt).toStream()) {
            chunks.forEach(resp -> {
                readUsage(resp, tokens);
                if (resp.getResult() == null || resp.getResult().getOutput() == null) {
                    return;
                }
                AssistantMessage out = resp.getResult().getOutput();
                String text = out.getText();
                if (text != null && !text.isEmpty()) {
                    content.append(text);
                    onDelta.accept(text);
                }
                // 框架已在 API 层把分片合并好：整组 tool_calls 一次性到达，直接覆盖取最后一组
                List<AssistantMessage.ToolCall> got = out.getToolCalls();
                if (got != null && !got.isEmpty()) {
                    calls.clear();
                    for (AssistantMessage.ToolCall tc : got) {
                        if (tc.name() == null || tc.name().isBlank()) {
                            // 认不出的形态宁可报错，也不静默丢调用让模型空转
                            throw new IllegalStateException(
                                    "spring-ai 返回的 tool_calls 缺少函数名，无法继续；请保留本次日志用于排查");
                        }
                        calls.add(new ToolCall(tc.id(), tc.name(), tc.arguments()));
                    }
                }
            });
        }
        return finish(content.toString(), calls, tokens, started);
    }

    private Turn callOnce(Prompt prompt, long started, Consumer<String> onDelta) {
        ChatResponse resp = chatModel.call(prompt);
        int[] tokens = {0, 0};
        readUsage(resp, tokens);
        StringBuilder content = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        if (resp.getResult() != null && resp.getResult().getOutput() != null) {
            AssistantMessage out = resp.getResult().getOutput();
            if (out.getText() != null && !out.getText().isEmpty()) {
                content.append(out.getText());
                onDelta.accept(out.getText());
            }
            if (out.getToolCalls() != null) {
                for (AssistantMessage.ToolCall tc : out.getToolCalls()) {
                    if (tc.name() != null && !tc.name().isBlank()) {
                        calls.add(new ToolCall(tc.id(), tc.name(), tc.arguments()));
                    }
                }
            }
        }
        return finish(content.toString(), calls, tokens, started);
    }

    private void readUsage(ChatResponse resp, int[] tokens) {
        if (resp == null || resp.getMetadata() == null || resp.getMetadata().getUsage() == null) {
            return;
        }
        Integer in = resp.getMetadata().getUsage().getPromptTokens();
        Integer out = resp.getMetadata().getUsage().getCompletionTokens();
        // 中间帧是 0/0，只认非零值，最后一次非零胜出
        if (in != null && in > 0) {
            tokens[0] = in;
        }
        if (out != null && out > 0) {
            tokens[1] = out;
        }
    }

    private Turn finish(String content, List<ToolCall> calls, int[] tokens, long started) {
        int in = tokens[0];
        int out = tokens[1];
        if (out == 0 && !content.isEmpty()) {
            out = Math.max(1, content.length() * 2 / 3);
            log.warn("流式响应没有 usage，输出 token 按字数估算：{}（in={}）", out, in);
        }
        if (content.isEmpty() && calls.isEmpty()) {
            log.warn("自由提问返回空内容（in={} out={}），可能思考吃光了 max-tokens", in, out);
        }
        return new Turn(content, calls, in, out, System.currentTimeMillis() - started);
    }

    private OpenAiChatOptions.Builder options(JsonNode tools) {
        OpenAiChatOptions.Builder ob = OpenAiChatOptions.builder()
                .model(model)
                .temperature(profile.temperature())
                // 必须是 max_tokens：DeepSeek 不认 max_completion_tokens（给 20 也照常吐上千 token）
                .maxTokens(profile.maxTokensOut())
                // 自动执行会让框架自己递归到模型不再要工具为止，轮次上限必须留在业务层
                .internalToolExecutionEnabled(false)
                .streamUsage(caps.supportsStreamUsage());
        if (tools != null) {
            ob.tools(functionTools(tools));
        }
        return ob;
    }

    private List<OpenAiApi.FunctionTool> functionTools(JsonNode tools) {
        List<OpenAiApi.FunctionTool> out = new ArrayList<>();
        for (JsonNode t : tools) {
            JsonNode fn = t.path("function");
            String name = fn.path("name").asText("");
            if (name.isBlank()) {
                continue;
            }
            JsonNode params = fn.path("parameters");
            String schema = params.isMissingNode() ? "{\"type\":\"object\",\"properties\":{}}" : params.toString();
            out.add(new OpenAiApi.FunctionTool(
                    OpenAiApi.FunctionTool.Type.FUNCTION,
                    new OpenAiApi.FunctionTool.Function(fn.path("description").asText(""), name, schema)));
        }
        return out;
    }

    private List<org.springframework.ai.chat.messages.Message> toSpringMessages(List<Message> in) {
        List<org.springframework.ai.chat.messages.Message> out = new ArrayList<>(in.size());
        for (Message m : in) {
            switch (m.role()) {
                case "system" -> out.add(new SystemMessage(m.content() == null ? "" : m.content()));
                case "user" -> out.add(new UserMessage(m.content() == null ? "" : m.content()));
                case "assistant" -> out.add(AssistantMessage.builder()
                        .content(m.content() == null ? "" : m.content())
                        .toolCalls(toSpringCalls(m.toolCalls()))
                        .build());
                case "tool" -> out.add(ToolResponseMessage.builder()
                        .responses(List.of(new ToolResponseMessage.ToolResponse(
                                m.toolCallId(), "", m.content() == null ? "" : m.content())))
                        .build());
                default -> out.add(new UserMessage(m.content() == null ? "" : m.content()));
            }
        }
        return out;
    }

    private List<AssistantMessage.ToolCall> toSpringCalls(List<ToolCall> calls) {
        if (calls == null || calls.isEmpty()) {
            return List.of();
        }
        List<AssistantMessage.ToolCall> out = new ArrayList<>(calls.size());
        for (ToolCall c : calls) {
            out.add(new AssistantMessage.ToolCall(c.id(), "function", c.name(),
                    c.arguments() == null ? "{}" : c.arguments()));
        }
        return out;
    }

    private String describe(Throwable e) {
        Throwable root = NestedExceptionUtils.getMostSpecificCause(e);
        if (root instanceof RestClientResponseException sync) {
            return describe(sync.getStatusCode().value(), sync.getResponseBodyAsString());
        }
        if (root instanceof WebClientResponseException async) {
            return describe(async.getStatusCode().value(), async.getResponseBodyAsString());
        }
        return "spring-ai 调用失败：" + root.getClass().getSimpleName()
                + (root.getMessage() == null ? "" : " - " + clip(root.getMessage(), 200));
    }

    private String describe(int status, String body) {
        return switch (status) {
            case 401 -> "API key 无效（401）";
            case 402 -> "余额不足（402），去控制台充值后再试";
            case 403 -> "key 没有该模型权限（403）：" + model;
            case 404 -> "接口路径不对（404），检查 app.agent.base-url 与 completionsPath";
            case 429 -> "触发限流（429），稍后再试";
            default -> "模型返回 HTTP " + status + "：" + clip(body, 200);
        };
    }

    @Override
    public boolean ready() {
        return chatModel != null;
    }

    @Override
    public String modelName() {
        return model;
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
