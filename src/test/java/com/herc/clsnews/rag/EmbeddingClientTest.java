package com.herc.clsnews.rag;

import com.herc.clsnews.config.AppProps;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class EmbeddingClientTest {

    @Test
    void 批量编码_按返回下标对齐并归一化() throws Exception {
        String body = """
                {"object":"list","model":"BAAI/bge-m3","data":[
                  {"object":"embedding","index":1,"embedding":[0,3,0,4]},
                  {"object":"embedding","index":0,"embedding":[3,4,0,0]}],
                 "usage":{"prompt_tokens":8,"total_tokens":8}}
                """;
        try (Stub stub = new Stub(200, body)) {
            EmbeddingClient client = client(stub, 4);

            List<float[]> out = client.embed(List.of("第一段", "第二段"));

            assertThat(out).hasSize(2);
            assertThat(out.get(0)[0]).isCloseTo(0.6f, within(1e-6f));
            assertThat(out.get(0)[1]).isCloseTo(0.8f, within(1e-6f));
            assertThat(out.get(0)[2]).isCloseTo(0f, within(1e-6f));
            assertThat(out.get(0)[3]).isCloseTo(0f, within(1e-6f));
            assertThat(out.get(1)[0]).isCloseTo(0f, within(1e-6f));
            assertThat(out.get(1)[1]).isCloseTo(0.6f, within(1e-6f));
            assertThat(out.get(1)[2]).isCloseTo(0f, within(1e-6f));
            assertThat(out.get(1)[3]).isCloseTo(0.8f, within(1e-6f));
            assertThat(stub.hits.get()).isEqualTo(1);
            assertThat(stub.lastBody()).contains("BAAI/bge-m3").contains("第一段").contains("第二段");
        }
    }

    @Test
    void 维度与配置不符_直接抛错不落库() throws Exception {
        String body = """
                {"object":"list","data":[{"object":"embedding","index":0,"embedding":[1,0,0]}],
                 "usage":{"prompt_tokens":2,"total_tokens":2}}
                """;
        try (Stub stub = new Stub(200, body)) {
            EmbeddingClient client = client(stub, 4);
            assertThatThrownBy(() -> client.embed(List.of("维度不对")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("维度不符");
        }
    }

    @Test
    void 限流429_重试到上限后失败() throws Exception {
        try (Stub stub = new Stub(429, "{\"error\":{\"message\":\"rate limited\"}}")) {
            EmbeddingClient client = client(stub, 4);
            assertThatThrownBy(() -> client.embed(List.of("被限流")))
                    .isInstanceOf(RuntimeException.class);
            // 1 次原始 + 2 次重试：免费档一定会撞到 429，重试次数写多了只会放大压力
            assertThat(stub.hits.get()).isEqualTo(3);
        }
    }

    @Test
    void 未配置key_不可用且调用明确报错() {
        AppProps props = new AppProps();
        props.getRag().getEmbedding().setBaseUrl("http://127.0.0.1:1");
        props.getRag().getEmbedding().setDimensions(4);
        EmbeddingClient client = new EmbeddingClient(props);

        assertThat(client.ready()).isFalse();
        assertThatThrownBy(() -> client.embedQuery("任意"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未配置");
    }

    @Test
    void baseUrl带v1时不会拼成双v1() throws Exception {
        String body = """
                {"object":"list","data":[{"object":"embedding","index":0,"embedding":[1,0,0,0]}],
                 "usage":{"prompt_tokens":1,"total_tokens":1}}
                """;
        try (Stub stub = new Stub(200, body)) {
            AppProps props = new AppProps();
            props.getRag().getEmbedding().setBaseUrl(stub.baseUrl() + "/v1");
            props.getRag().getEmbedding().setApiKey("sk-test");
            props.getRag().getEmbedding().setDimensions(4);

            new EmbeddingClient(props).embedQuery("测试");

            assertThat(stub.lastPath()).isEqualTo("/v1/embeddings");
        }
    }

    private static EmbeddingClient client(Stub stub, int dims) {
        AppProps props = new AppProps();
        props.getRag().getEmbedding().setBaseUrl(stub.baseUrl());
        props.getRag().getEmbedding().setApiKey("sk-test");
        props.getRag().getEmbedding().setDimensions(dims);
        return new EmbeddingClient(props);
    }

    private static final class Stub implements AutoCloseable {

        private final HttpServer server;
        private final AtomicInteger hits = new AtomicInteger();
        private final List<String> bodies = new CopyOnWriteArrayList<>();
        private final List<String> paths = new CopyOnWriteArrayList<>();

        Stub(int status, String responseBody) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                hits.incrementAndGet();
                paths.add(ex.getRequestURI().getPath());
                bodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(status, bytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(bytes);
                }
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
