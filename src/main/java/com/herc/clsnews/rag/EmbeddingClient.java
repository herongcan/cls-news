package com.herc.clsnews.rag;

import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.retry.policy.SimpleRetryPolicy;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.List;

@Component
public class EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingClient.class);

    private final AppProps.Rag.Embedding cfg;

    private final OpenAiEmbeddingModel model;

    public EmbeddingClient(AppProps props) {
        this.cfg = props.getRag().getEmbedding();
        this.model = build();
    }

    private OpenAiEmbeddingModel build() {
        String key = cfg.getApiKey() == null ? "" : cfg.getApiKey().trim();
        if (key.isBlank()) {
            log.warn("未配置 app.rag.embedding.api-key，语义索引与检索不可用（关键词检索不受影响）");
            return null;
        }
        String base = trimSlash(cfg.getBaseUrl());
        // 配置习惯写 https://api.siliconflow.cn/v1，而默认 path 已是 /v1/embeddings，直接拼会成 /v1/v1
        String path = base.endsWith("/v1") ? "/embeddings" : "/v1/embeddings";

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(cfg.getTimeoutMs());

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(base)
                .embeddingsPath(path)
                .apiKey(key)
                .restClientBuilder(RestClient.builder().requestFactory(factory))
                .build();

        // 不传 dimensions：bge-m3 维度固定 1024，部分兼容层不认这个参数会直接 400，
        // 维度改由返回结果校验兜底
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .model(cfg.getModel())
                .build();

        log.info("语义检索 embedding 就绪：{} @ {}（{} 维）", cfg.getModel(), base, cfg.getDimensions());
        return new OpenAiEmbeddingModel(api, MetadataMode.EMBED, options, retryTemplate());
    }

    private RetryTemplate retryTemplate() {
        // 框架这层只留一次：它的重试只覆盖 embed(Document) 分支，embedForResponse 走不到，
        // 重试统一放到本类的 callWithRetry，次数才可预期也可断言
        RetryTemplate template = new RetryTemplate();
        template.setRetryPolicy(new SimpleRetryPolicy(1));
        return template;
    }

    public boolean ready() {
        return model != null;
    }

    public String indexVersion() {
        return cfg.getIndexVersion();
    }

    public String modelName() {
        return cfg.getModel();
    }

    public int dimensions() {
        return cfg.getDimensions();
    }

    public float[] embedQuery(String text) {
        return embed(List.of(text)).get(0);
    }

    public List<float[]> embed(List<String> texts) {
        if (model == null) {
            throw new IllegalStateException("embedding 未配置");
        }
        if (texts.isEmpty()) {
            return List.of();
        }
        EmbeddingResponse response = callWithRetry(texts);
        List<Embedding> results = response.getResults();
        if (results == null || results.size() != texts.size()) {
            throw new IllegalStateException("embedding 返回条数不符：输入 " + texts.size()
                    + "，返回 " + (results == null ? 0 : results.size()));
        }

        float[][] ordered = new float[texts.size()][];
        for (int i = 0; i < results.size(); i++) {
            Embedding e = results.get(i);
            // 部分渠道不回 index，此时按数组顺序对齐，不能直接当 0 用
            int idx = e.getIndex() == null ? i : e.getIndex();
            if (idx < 0 || idx >= texts.size() || ordered[idx] != null) {
                throw new IllegalStateException("embedding 返回下标异常：" + idx);
            }
            ordered[idx] = normalize(validate(e.getOutput()));
        }
        List<float[]> out = new ArrayList<>(texts.size());
        for (float[] v : ordered) {
            if (v == null) {
                throw new IllegalStateException("embedding 返回缺项");
            }
            out.add(v);
        }
        return out;
    }

    private EmbeddingResponse callWithRetry(List<String> texts) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return model.embedForResponse(texts);
            } catch (RuntimeException e) {
                last = e;
                if (attempt == 3 || !retryable(e)) {
                    break;
                }
                sleep(500L * attempt);
            }
        }
        throw last == null ? new IllegalStateException("embedding 调用失败") : last;
    }

    private static boolean retryable(Throwable e) {
        Throwable t = e;
        while (t != null) {
            // Spring AI 把 429 也归进 NonTransient（实测 1.1.8 抛的就是它），
            // 但免费档限流恰恰是唯一值得立刻重试的 4xx，只能按消息认
            if (t instanceof NonTransientAiException) {
                return isRateLimited(t.getMessage());
            }
            if (t instanceof TransientAiException
                    || t instanceof HttpClientErrorException.TooManyRequests
                    || t instanceof ResourceAccessException) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private static boolean isRateLimited(String message) {
        if (message == null) {
            return false;
        }
        String m = message.toLowerCase(java.util.Locale.ROOT);
        return m.contains("429") || m.contains("rate limit") || m.contains("too many requests");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private float[] validate(float[] v) {
        if (v == null || v.length != cfg.getDimensions()) {
            throw new IllegalStateException("embedding 维度不符：期望 " + cfg.getDimensions()
                    + "，实际 " + (v == null ? 0 : v.length));
        }
        double sum = 0;
        for (float x : v) {
            if (!Float.isFinite(x)) {
                throw new IllegalStateException("embedding 含非法数值");
            }
            sum += (double) x * x;
        }
        if (sum <= 1e-12) {
            throw new IllegalStateException("embedding 是零向量");
        }
        return v;
    }

    private float[] normalize(float[] v) {
        double sum = 0;
        for (float x : v) {
            sum += (double) x * x;
        }
        double norm = Math.sqrt(sum);
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = (float) (v[i] / norm);
        }
        return out;
    }

    private static String trimSlash(String s) {
        String v = s == null ? "" : s.trim();
        while (v.endsWith("/")) {
            v = v.substring(0, v.length() - 1);
        }
        return v;
    }
}
