package com.herc.clsnews.agent;

import com.herc.clsnews.ai.LlmCredential;
import com.herc.clsnews.ai.LlmKey;
import com.herc.clsnews.config.AppProps;
import org.springframework.stereotype.Component;

/**
 * 「一份模型连接」的解析结果：自由问答这条链路的全部可调项，读一次定稿。
 *
 * <p>存在的理由是两个实现各自都在做同一件事：
 * <pre>
 *   model   = firstNonBlank(agent.model,   analysis.model,   "deepseek-flash")
 *   baseUrl = firstNonBlank(agent.baseUrl, analysis.baseUrl, "https://api.deepseek.com")
 *   key     = llmKey.forBaseUrl(baseUrl)
 *   caps    = ProviderCaps.from(agent)
 * </pre>
 * 这段「留空则继承 analysis」的规则以前只在 application.yml 的注释里，代码里抄了两份 ——
 * 抄漏一行就是「分析能用、问答 401」。现在只有这一处，两个客户端只消费结果。
 *
 * <p>为什么不做成 record 直接绑定到配置文件：agent 的 model/base-url 是「留空继承」语义，
 * 需要跨两个配置组做解析，这不是 Spring 的绑定能表达的，而是一次构造期计算。
 */
@Component
public class LlmProfile {

    static final String DEFAULT_MODEL = "deepseek-flash";

    static final String DEFAULT_BASE_URL = "https://api.deepseek.com";

    private final String model;
    private final String baseUrl;
    /** 解析不到时为 null：调用方据此判断「能不能发请求」，而不是靠空字符串猜。 */
    private final String apiKey;
    private final ProviderCaps caps;
    private final int timeoutMs;
    private final double temperature;
    private final int maxTokensOut;
    private final boolean probeOnStart;

    public LlmProfile(AppProps props, LlmKey llmKey) {
        AppProps.Agent agent = props.getAgent();
        AppProps.Analysis analysis = props.getAnalysis();

        this.model = pick(agent.getModel(), analysis.getModel(), DEFAULT_MODEL);
        this.baseUrl = pick(agent.getBaseUrl(), analysis.getBaseUrl(), DEFAULT_BASE_URL);
        this.caps = ProviderCaps.from(agent);
        this.timeoutMs = agent.getTimeoutMs();
        this.temperature = agent.getTemperature();
        this.maxTokensOut = agent.getMaxTokensOut();
        this.probeOnStart = agent.isProbeOnStart();

        // key 全站共用一份（LlmKey 启动时解析过一次）；这里按 baseUrl 再判一次能不能发
        LlmCredential.Resolved cred = llmKey.forBaseUrl(this.baseUrl);
        this.apiKey = cred == null ? null : cred.value();
    }

    public String model() {
        return model;
    }

    public String baseUrl() {
        return baseUrl;
    }

    public String apiKey() {
        return apiKey;
    }

    public boolean ready() {
        return apiKey != null;
    }

    public ProviderCaps caps() {
        return caps;
    }

    public int timeoutMs() {
        return timeoutMs;
    }

    public double temperature() {
        return temperature;
    }

    public int maxTokensOut() {
        return maxTokensOut;
    }

    public boolean probeOnStart() {
        return probeOnStart;
    }

    private static String pick(String own, String inherited, String fallback) {
        if (own != null && !own.isBlank()) {
            return own.trim();
        }
        if (inherited != null && !inherited.isBlank()) {
            return inherited.trim();
        }
        return fallback;
    }
}
