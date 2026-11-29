package com.herc.clsnews.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class LlmKey {

    private static final Logger log = LoggerFactory.getLogger(LlmKey.class);

    private final LlmCredential.Resolved resolved;

    public LlmKey(AppProps props, ObjectMapper mapper) {
        AppProps.Analysis ana = props.getAnalysis();
        AppProps.Agent agent = props.getAgent();

        String anaKey = ana.getApiKey() == null ? "" : ana.getApiKey().trim();
        String agentKey = agent.getApiKey() == null ? "" : agent.getApiKey().trim();
        String site = anaKey.isBlank() ? agentKey : anaKey;

        if (anaKey.isBlank() && !agentKey.isBlank()) {
            log.warn("app.agent.api-key 已废弃：key 现在全站共用一份，请挪到 app.analysis.api-key。"
                    + "本次仍按旧字段生效 —— 但下次换 key 时只改 analysis，问答会跟着一起变，这是预期行为");
        } else if (!anaKey.isBlank() && !agentKey.isBlank() && !anaKey.equals(agentKey)) {
            log.warn("app.analysis.api-key 与 app.agent.api-key 不一致（{} vs {}）：只保留 analysis 那份，"
                            + "agent 那份被忽略。两把 key 并存会造出「分析能用、问答 401」这种两边看起来都对的问题",
                    LlmCredential.mask(anaKey), LlmCredential.mask(agentKey));
        }

        // 用 analysis 的 base-url 解析：它是站点级主配置，auth.json 那条兜底规则也以它为准
        // （换中转站还去读官方 auth.json，等于把官方 key 发给第三方）
        this.resolved = LlmCredential.find(site, ana.getBaseUrl(), mapper);

        if (resolved == null) {
            // provider=stub 时根本不会发请求，缺 key 不是故障，不该用 ERROR 吓人
            if ("deepseek".equalsIgnoreCase(ana.getProvider())) {
                log.error("模型 key 未配置（单条分析与自由问答都不可用，采集照常）：{}",
                        LlmCredential.hint().lines().findFirst().orElse(""));
            } else {
                log.info("provider={} 不需要 key，跳过", ana.getProvider());
            }
        } else {
            log.info("模型 key 就绪：{}（来自 {}），单条分析与自由问答共用",
                    LlmCredential.mask(resolved.value()), resolved.source());
        }
    }

    public LlmCredential.Resolved forBaseUrl(String baseUrl) {
        if (resolved == null) {
            return null;
        }
        boolean fromAuthFile = resolved.source().endsWith("auth.json");
        if (fromAuthFile && (baseUrl == null || !baseUrl.contains("deepseek"))) {
            log.warn("key 来自 auth.json，但 base-url={} 不是 deepseek 官方，拒绝发送（防止官方 key 被转发给第三方）",
                    baseUrl);
            return null;
        }
        return resolved;
    }

    public boolean present() {
        return resolved != null;
    }

    public String masked() {
        return resolved == null ? "未配置" : LlmCredential.mask(resolved.value());
    }

    public String source() {
        return resolved == null ? "未配置" : resolved.source();
    }
}
