package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 渠道探针：三态判定 + 真发一次请求。
 *
 * <p>判定部分（{@link ProviderProber#interpret}）是纯函数，逐条钉住「支持 / 不支持 / 无法确认」
 * 的边界；发送部分用本地 HttpServer 打桩，验的是「请求体里真的带了 tools、路径没拼错」。
 * 探针是从手写客户端里搬出来的唯一一段裸 HTTP 代码，漏测一次就会在换渠道时给出错误结论。
 */
class ProviderProberTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String TOOL_CALL_BODY = """
            {"choices":[{"message":{"role":"assistant","content":null,
              "tool_calls":[{"id":"call_1","type":"function",
                "function":{"name":"echo","arguments":"{\\"text\\":\\"ping\\"}"}}]}}],
             "usage":{"prompt_tokens":80,"completion_tokens":20}}""";

    private static final String PLAIN_ANSWER_BODY = """
            {"choices":[{"message":{"role":"assistant","content":"你好，我不需要调用工具。"}}],
             "usage":{"prompt_tokens":80,"completion_tokens":12}}""";

    // ---------------------------------------------------------------- 判定

    @Test
    @DisplayName("模型回了 tool_calls ⇒ 支持，置信")
    void toolCallsMeansSupported() {
        ProviderProbe p = ProviderProber.interpret(200, TOOL_CALL_BODY, 820, "deepseek-flash");
        assertTrue(p.ok());
        assertEquals(Boolean.TRUE, p.toolsSupported());
        assertEquals(820, p.latencyMs());
        assertEquals("deepseek-flash", p.model());
        assertThat(p.note()).contains("tool_calls");
    }

    @Test
    @DisplayName("200 但没调工具 ⇒ 无法确认（null），不是不支持")
    void plainAnswerIsUnknownNotFalse() {
        ProviderProbe p = ProviderProber.interpret(200, PLAIN_ANSWER_BODY, 640, "m");
        assertTrue(p.ok(), "探针本身跑通了");
        assertNull(p.toolsSupported(), "不能因为模型不听话就判渠道不支持");
        assertThat(p.note()).contains("无法确认");
    }

    @Test
    @DisplayName("400 且错误体提到 tools ⇒ 探针成功 + 结论「不支持」")
    void rejectedToolsIsAConclusionNotAFailure() {
        String body = "{\"error\":{\"message\":\"Unrecognized request argument supplied: tools\"}}";
        ProviderProbe p = ProviderProber.interpret(400, body, 300, "relay");
        assertTrue(p.ok(), "请求发出去了、也被理解了，只是没这个能力 —— 这正是要的答案");
        assertEquals(Boolean.FALSE, p.toolsSupported());
        assertThat(p.note()).contains("HTTP 400");
    }

    @Test
    @DisplayName("401 鉴权失败 ⇒ 探针失败，不能算「不支持 tools」")
    void authFailureIsProbeFailure() {
        ProviderProbe p = ProviderProber.interpret(401,
                "{\"error\":{\"message\":\"Invalid API key\"}}", 120, "m");
        assertFalse(p.ok());
        assertNull(p.toolsSupported());
        assertThat(p.note()).contains("401");
    }

    @Test
    @DisplayName("200 但响应不是 JSON ⇒ 探针失败（多半是打到了 HTML 网关）")
    void htmlBodyIsFailure() {
        ProviderProbe p = ProviderProber.interpret(200, "<html>gateway</html>", 90, "m");
        assertFalse(p.ok());
        assertThat(p.note()).contains("JSON");
    }

    @Test
    @DisplayName("没探过 ≠ 探失败：两个状态必须分开")
    void neverIsDistinctFromFailed() {
        ProviderProbe never = ProviderProbe.never();
        ProviderProbe failed = ProviderProbe.failed("m", 100, "连不上");
        assertFalse(never.ok());
        assertEquals(0, never.at(), "没探过没有时间戳");
        assertThat(never.note()).contains("还没探测过");
        assertFalse(failed.ok());
        assertThat(failed.at()).isGreaterThan(0);
        assertThat(failed.note()).contains("连不上");
    }

    // ---------------------------------------------------------------- 发送

    @Test
    @DisplayName("没 key：探针失败，不冒充「不支持工具」")
    void noKeyIsFailureNotUnsupported() {
        ProviderProber prober = new ProviderProber(MAPPER, profile("http://127.0.0.1:1", null));

        ProviderProbe p = prober.probeTools();

        assertFalse(p.ok());
        assertNull(p.toolsSupported(), "没跑起来和跑起来不支持是两件事");
        assertEquals(0, p.latencyMs());
        assertThat(p.note()).contains("API key");
        assertThat(prober.lastProbe()).isSameAs(p);
    }

    @Test
    @DisplayName("真发一次：请求体带 tools、路径是 /chat/completions、结果回落 lastProbe")
    void probeSendsEchoTool() throws Exception {
        try (Stub stub = new Stub(200, TOOL_CALL_BODY)) {
            ProviderProber prober = new ProviderProber(MAPPER, profile(stub.baseUrl(), "sk-test"));

            ProviderProbe p = prober.probeTools();

            assertTrue(p.ok());
            assertEquals(Boolean.TRUE, p.toolsSupported());
            assertEquals(1, stub.hits.get());
            assertThat(stub.lastPath()).isEqualTo("/chat/completions");
            assertThat(stub.lastBody())
                    .contains("\"tools\"")
                    .contains("\"echo\"")
                    .contains("\"deepseek-flash\"");
            assertThat(prober.lastProbe()).isSameAs(p);
        }
    }

    private static LlmProfile profile(String baseUrl, String apiKey) {
        LlmProfile p = mock(LlmProfile.class);
        when(p.baseUrl()).thenReturn(baseUrl);
        when(p.apiKey()).thenReturn(apiKey);
        when(p.model()).thenReturn("deepseek-flash");
        when(p.timeoutMs()).thenReturn(3_000);
        when(p.probeOnStart()).thenReturn(false);
        return p;
    }

    private static final class Stub implements AutoCloseable {

        private final HttpServer server;
        private final AtomicInteger hits = new AtomicInteger();
        private final List<String> bodies = new CopyOnWriteArrayList<>();
        private final List<String> paths = new CopyOnWriteArrayList<>();

        Stub(int status, String body) throws IOException {
            byte[] payload = body.getBytes(StandardCharsets.UTF_8);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", (HttpExchange ex) -> {
                hits.incrementAndGet();
                bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                paths.add(ex.getRequestURI().getPath());
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, payload.length);
                ex.getResponseBody().write(payload);
                ex.close();
            });
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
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
