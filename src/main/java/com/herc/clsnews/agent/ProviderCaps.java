package com.herc.clsnews.agent;

import com.herc.clsnews.config.AppProps;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public record ProviderCaps(
        String provider,
        boolean supportsTools,
        boolean supportsStream,
        boolean supportsStreamUsage,
        int contextWindow,
        int maxOutputTokens) {

    public static final int MIN_CONTEXT_WINDOW = 16_000;

    public static ProviderCaps from(AppProps.Agent cfg) {
        int window = cfg.getContextWindow();
        if (window < MIN_CONTEXT_WINDOW) {
            log.warn("app.agent.context-window={} 小于下限 {}，按 {} 处理（再小自由提问跑不动）",
                    window, MIN_CONTEXT_WINDOW, MIN_CONTEXT_WINDOW);
            window = MIN_CONTEXT_WINDOW;
        }
        return new ProviderCaps(
                firstNonBlank(cfg.getProvider(), "unknown"),
                cfg.isSupportsTools(),
                cfg.isSupportsStream(),
                cfg.isSupportsStreamUsage(),
                window,
                cfg.getMaxTokensOut());
    }

    public boolean canResearch() {
        return supportsTools;
    }

    public String describe() {
        return provider + " · tools=" + (supportsTools ? "yes" : "no")
                + " · stream=" + (supportsStream ? "yes" : "no")
                + (supportsStream ? "/usage=" + (supportsStreamUsage ? "yes" : "no") : "")
                + " · ctx=" + contextWindow;
    }

    private static String firstNonBlank(String a, String fallback) {
        return a == null || a.isBlank() ? fallback : a.trim();
    }
}
