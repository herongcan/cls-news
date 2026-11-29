package com.herc.clsnews.agent;

import java.time.Instant;

public record ProviderProbe(
        boolean ok,
        Boolean toolsSupported,
        long latencyMs,
        String model,
        String note,
        long at) {

    public static ProviderProbe never() {
        return new ProviderProbe(false, null, 0, "", "还没探测过（POST /api/agent/provider/probe 触发，约 1 分钱）", 0);
    }

    public static ProviderProbe failed(String model, long latencyMs, String note) {
        return new ProviderProbe(false, null, latencyMs, model, note, now());
    }

    public static ProviderProbe done(String model, long latencyMs, Boolean tools, String note) {
        return new ProviderProbe(true, tools, latencyMs, model, note, now());
    }

    public static ProviderProbe rejected(String model, long latencyMs, String note) {
        return new ProviderProbe(true, Boolean.FALSE, latencyMs, model, note, now());
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }
}
