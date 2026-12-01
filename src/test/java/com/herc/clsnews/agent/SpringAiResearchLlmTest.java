package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.ai.LlmKey;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.metrics.AiMetrics;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

// 帧来自 2026-11-30 对 deepseek 官方渠道的真实抓包（原始记录在本地 notes/，未入库），
// 只删掉了纯 reasoning_content 的帧，其余原样保留
class SpringAiResearchLlmTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String TOOLS = """
            [{"type":"function","function":{"name":"search_news","description":"按关键词检索财联社电报",
              "parameters":{"type":"object","properties":{"query":{"type":"string"},"limit":{"type":"integer"}},
              "required":["query"]}}}]
            """;

    @Test
    void 流式工具轮_一次请求且调用参数精确还原() throws Exception {
        try (Stub stub = new Stub("tool-2calls.sse", "text/event-stream")) {
            List<String> deltas = new ArrayList<>();
            ResearchLlm.Turn turn = llm(stub, true).chat(messages(), tools(), deltas::add);

            assertThat(stub.hits.get()).isEqualTo(1);
            assertThat(turn.toolCalls()).hasSize(2);
            assertThat(turn.toolCalls().get(0).id()).isEqualTo("call_00_VWU4NppW0y9r0MfQY83z6717");
            assertThat(turn.toolCalls().get(0).name()).isEqualTo("search_news");
            assertThat(turn.toolCalls().get(0).arguments()).isEqualTo("{\"query\": \"降准\", \"limit\": 10}");
            assertThat(turn.toolCalls().get(1).arguments()).isEqualTo("{\"query\": \"美联储 利率\", \"limit\": 10}");

            assertThat(turn.content()).isEqualTo("我来分别检索这两个主题的最新进展。");
            assertThat(String.join("", deltas)).isEqualTo(turn.content());
            assertThat(turn.tokensIn()).isEqualTo(356);
            assertThat(turn.tokensOut()).isEqualTo(160);

            String body = stub.lastBody();
            assertThat(body).contains("search_news").contains("include_usage").contains("\"stream\":true");
            assertThat(stub.lastPath()).isEqualTo("/chat/completions");
        }
    }

    @Test
    void 流式纯正文_思考不进正文() throws Exception {
        try (Stub stub = new Stub("text-only.sse", "text/event-stream")) {
            List<String> deltas = new ArrayList<>();
            ResearchLlm.Turn turn = llm(stub, true).chat(messages(), null, deltas::add);

            assertThat(stub.hits.get()).isEqualTo(1);
            // 原始帧里有 160 帧 reasoning_content，正文只有 3 帧
            assertThat(turn.content()).isEqualTo("今天是星期四。");
            assertThat(String.join("", deltas)).isEqualTo("今天是星期四。");
            assertThat(turn.toolCalls()).isEmpty();
            assertThat(turn.tokensIn()).isEqualTo(47);
            assertThat(turn.tokensOut()).isEqualTo(164);
        }
    }

    @Test
    void 非流式走整包_正文与工具调用都取到() throws Exception {
        try (Stub stub = new Stub("chat-whole.json", "application/json")) {
            ResearchLlm.Turn turn = llm(stub, false).chat(messages(), tools());

            assertThat(stub.hits.get()).isEqualTo(1);
            assertThat(turn.content()).isEqualTo("整包回答：已查到降准相关消息。");
            assertThat(turn.toolCalls()).hasSize(1);
            assertThat(turn.toolCalls().get(0).arguments()).isEqualTo("{\"query\":\"降准\"}");
            assertThat(turn.tokensIn()).isEqualTo(111);
            assertThat(turn.tokensOut()).isEqualTo(22);
            assertThat(stub.lastBody()).doesNotContain("\"stream\":true");
        }
    }

    private SpringAiResearchLlm llm(Stub stub, boolean stream) {
        return llm(stub, stream, new SimpleMeterRegistry());
    }

    private SpringAiResearchLlm llm(Stub stub, boolean stream, SimpleMeterRegistry meters) {
        AppProps props = new AppProps();
        AppProps.Analysis ana = props.getAnalysis();
        ana.setApiKey("test-key");
        ana.setBaseUrl("http://127.0.0.1:" + stub.port());
        ana.setModel("deepseek-flash");
        ana.setProvider("deepseek");

        AppProps.Agent agent = props.getAgent();
        agent.setModel("");
        agent.setBaseUrl("");
        agent.setProvider("deepseek");
        agent.setTimeoutMs(5_000);
        agent.setMaxTokensOut(1_500);
        agent.setTemperature(0.2);
        agent.setSupportsTools(true);
        agent.setSupportsStream(stream);
        agent.setSupportsStreamUsage(true);

        return new SpringAiResearchLlm(new LlmProfile(props, new LlmKey(props, MAPPER)),
                new AiMetrics(meters));
    }

    @Test
    @DisplayName("每次 chat 落一次 cls.llm.call{op=agent}，失败那一次也要落")
    void recordsLlmCallMeter() throws Exception {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        try (Stub stub = new Stub("text-only.sse", "text/event-stream")) {
            llm(stub, true, meters).chat(messages(), null, d -> { });
            assertThat(meters.find(AiMetrics.LLM_CALL).tag("op", AiMetrics.OP_AGENT)
                    .timer().count())
                    .as("一次 chat = 一次模型请求")
                    .isEqualTo(1);
        }

        // 端口没人监听 → chat 抛异常，但请求已经发出去了：不记的话「失败率」永远是 0
        SimpleMeterRegistry failing = new SimpleMeterRegistry();
        AppProps props = new AppProps();
        props.getAnalysis().setApiKey("test-key");
        props.getAnalysis().setBaseUrl("http://127.0.0.1:1");
        props.getAgent().setProvider("deepseek");
        props.getAgent().setSupportsStream(false);
        props.getAgent().setTimeoutMs(2_000);
        SpringAiResearchLlm broken = new SpringAiResearchLlm(
                new LlmProfile(props, new LlmKey(props, MAPPER)), new AiMetrics(failing));
        assertThatCode(() -> broken.chat(messages(), null, d -> { }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(failing.find(AiMetrics.LLM_CALL).tag("op", AiMetrics.OP_AGENT).timer().count())
                .as("停表在 finally：超时/网络错也计入耗时")
                .isEqualTo(1);
    }

    private List<ResearchLlm.Message> messages() {
        List<ResearchLlm.Message> m = new ArrayList<>();
        m.add(ResearchLlm.Message.system("你是财经研究助手。需要事实时必须调用 search_news。"));
        m.add(ResearchLlm.Message.user("分别查一下降准和美联储利率的最新进展。"));
        return m;
    }

    private JsonNode tools() throws Exception {
        return MAPPER.readTree(TOOLS);
    }

    private static final class Stub implements AutoCloseable {

        private final HttpServer server;
        private final AtomicInteger hits = new AtomicInteger();
        private final List<String> bodies = new CopyOnWriteArrayList<>();
        private final List<String> paths = new CopyOnWriteArrayList<>();

        Stub(String fixture, String contentType) throws IOException {
            byte[] payload = Files.readAllBytes(
                    Path.of("src/test/resources/agent/frames", fixture));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", (HttpExchange ex) -> {
                hits.incrementAndGet();
                bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                paths.add(ex.getRequestURI().getPath());
                ex.getResponseHeaders().add("Content-Type", contentType);
                ex.sendResponseHeaders(200, payload.length);
                ex.getResponseBody().write(payload);
                ex.close();
            });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        String lastBody() {
            return bodies.isEmpty() ? "" : bodies.get(bodies.size() - 1);
        }

        String lastPath() {
            return paths.isEmpty() ? "" : paths.get(paths.size() - 1);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
