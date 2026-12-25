package com.herc.clsnews.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.metrics.AiMetrics;
import com.herc.clsnews.model.News;
import com.herc.clsnews.support.TestClock;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 分析流式协议：用本地 HttpServer 回放 DeepSeek 的 SSE 帧，验证增量回调、usage、重试边界。
 *
 * <p>帧形状照抄 {@code src/test/resources/agent/frames}（2026-11-30 官方渠道真实抓包）：
 * 推理模型先出若干 reasoning_content 帧，正文只在 delta.content 里。
 */
class DeepSeekAnalyzerStreamTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String JSON = """
            {"sentiment":"bullish","confidence":0.8,"summary":"算力需求超预期","sectors":["算力"],\
            "inference":"","stocks":[{"market":"A股","code":"sz300308","name":"中际旭创",\
            "impact":"bullish","reason":"订单增长"}],"model":"deepseek-flash"}""";

    @Test
    @DisplayName("流式：reasoning 不进正文，content 按序回调，usage 与解析结果正确")
    void streamDeltasParsed() throws Exception {
        try (Stub stub = new Stub(new Reply(200, "text/event-stream", sseFrames()))) {
            DeepSeekAnalyzer analyzer = analyzer(stub);
            List<String> deltas = new ArrayList<>();

            AnalysisResult r = analyzer.analyze(news(), deltas::add);

            assertThat(String.join("", deltas)).isEqualTo(JSON);
            assertThat(deltas).as("增量要分多次回调，不能攒成一整段").hasSizeGreaterThan(1);
            assertThat(r.sentiment()).isEqualTo("bullish");
            assertThat(r.confidence()).isEqualTo(0.8);
            assertThat(r.summary()).isEqualTo("算力需求超预期");
            assertThat(r.sectors()).containsExactly("算力");
            assertThat(r.stocks()).hasSize(1);
            assertThat(r.stocks().get(0).code()).isEqualTo("sz300308");
            assertThat(r.model()).isEqualTo("deepseek-flash");
            assertThat(analyzer.usage()).isEqualTo("calls=1 tokens=444");

            String body = stub.lastBody();
            assertThat(body).contains("\"stream\":true").contains("include_usage")
                    .contains("\"response_format\"").contains("json_object");
        }
    }

    @Test
    @DisplayName("5xx 在吐出第一个字之前可以重试一次，用户看不到重复内容")
    void retriesBeforeFirstDelta() throws Exception {
        String sse = sseFrames();
        String busy = "{\"error\":{\"message\":\"busy\"}}";
        try (Stub stub = new Stub()) {
            stub.script(List.of(new Reply(503, "application/json", busy),
                    new Reply(200, "text/event-stream", sse)));
            List<String> deltas = new ArrayList<>();

            AnalysisResult r = analyzer(stub).analyze(news(), deltas::add);

            assertThat(stub.hits.get()).isEqualTo(2);
            assertThat(String.join("", deltas)).isEqualTo(JSON);
            assertThat(r.summary()).isEqualTo("算力需求超预期");
        }
    }

    @Test
    @DisplayName("4xx 不重试：key 错再调一次也一样，白花钱")
    void doesNotRetryClientErrors() throws Exception {
        String denied = "{\"error\":{\"message\":\"bad key\"}}";
        try (Stub stub = new Stub(new Reply(401, "application/json", denied))) {
            assertThatThrownBy(() -> analyzer(stub).analyze(news(), s -> { }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("key 无效");
            assertThat(stub.hits.get()).isEqualTo(1);
        }
    }

    private static DeepSeekAnalyzer analyzer(Stub stub) {
        AppProps props = new AppProps();
        props.getAnalysis().setProvider("deepseek");
        props.getAnalysis().setBaseUrl("http://127.0.0.1:" + stub.port());
        props.getAnalysis().setApiKey("sk-test-0123456789");
        props.getAnalysis().setModel("deepseek-flash");
        props.getAnalysis().setTimeoutMs(5000);
        props.getAnalysis().setMaxTokens(512);
        LlmKey key = new LlmKey(props, MAPPER);
        return new DeepSeekAnalyzer(props, MAPPER, key, TestClock.cst(),
                new AiMetrics(new SimpleMeterRegistry()));
    }

    private static News news() {
        return new News(7L, "item-7", "算力需求超预期", "正文内容", null, 100L, "A",
                "[]", 0L, "analyzing", null, null, null);
    }

    private static String sseFrames() {
        List<String> frames = new ArrayList<>();
        frames.add(frame("""
                {"id":"1","model":"deepseek-flash","choices":[{"index":0,"delta":{"role":"assistant",\
                "content":null,"reasoning_content":"先想想板块映射"},"finish_reason":null}],"usage":null}"""));
        frames.add(frame("""
                {"id":"1","model":"deepseek-flash","choices":[{"index":0,"delta":{"content":\
                "{\\"sentiment\\":\\"bullish\\",\\"confidence\\":0.8,"},"finish_reason":null}],"usage":null}"""));
        frames.add(frame("""
                {"id":"1","model":"deepseek-flash","choices":[{"index":0,"delta":{"content":\
                "\\"summary\\":\\"算力需求超预期\\","},"finish_reason":null}],"usage":null}"""));
        String rest = JSON.substring(JSON.indexOf("\"sectors\"")).replace("\"", "\\\"");
        frames.add(frame("{\"id\":\"1\",\"model\":\"deepseek-flash\",\"choices\":[{\"index\":0,"
                + "\"delta\":{\"content\":\"" + rest + "\"},\"finish_reason\":null}],\"usage\":null}"));
        frames.add(frame("""
                {"id":"1","model":"deepseek-flash","choices":[{"index":0,"delta":{},\
                "finish_reason":"stop"}],"usage":{"prompt_tokens":321,"completion_tokens":123}}"""));
        frames.add("data: [DONE]\n\n");
        return String.join("", frames);
    }

    private static String frame(String json) {
        return "data: " + json + "\n\n";
    }

    private record Reply(int status, String contentType, String body) {
        byte[] bytes() {
            return body.getBytes(StandardCharsets.UTF_8);
        }
    }

    private static final class Stub implements AutoCloseable {
        private final HttpServer server;
        private final AtomicInteger hits = new AtomicInteger();
        private final List<String> bodies = new CopyOnWriteArrayList<>();
        private volatile List<Reply> replies;

        Stub(Reply... initial) throws IOException {
            replies = List.of(initial);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        void script(List<Reply> next) {
            this.replies = next;
        }

        private void handle(HttpExchange ex) throws IOException {
            int n = hits.incrementAndGet();
            bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            List<Reply> sc = replies;
            Reply reply = sc.isEmpty()
                    ? new Reply(500, "application/json", "{}")
                    : sc.get(Math.min(n - 1, sc.size() - 1));
            byte[] payload = reply.bytes();
            ex.getResponseHeaders().add("Content-Type", reply.contentType());
            ex.sendResponseHeaders(reply.status(), payload.length);
            ex.getResponseBody().write(payload);
            ex.close();
        }

        int port() {
            return server.getAddress().getPort();
        }

        String lastBody() {
            return bodies.isEmpty() ? "" : bodies.get(bodies.size() - 1);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
