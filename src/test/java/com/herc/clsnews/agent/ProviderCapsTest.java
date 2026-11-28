package com.herc.clsnews.agent;

import com.herc.clsnews.config.AppProps;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 供应商能力声明的解释逻辑。
 *
 * <p>这里只测「配置 → 能力对象」这一段，不碰网络。探针的响应判定见
 * {@link ProviderProbeTest} —— 两者分开测，是因为它们出错的方向不同：
 * 这一段错了会让功能整体不可用，那一段错了只是把结论读反。
 */
class ProviderCapsTest {

    @Test
    @DisplayName("默认配置：deepseek 全能力开、128k 窗口")
    void defaults() {
        ProviderCaps caps = ProviderCaps.from(new AppProps().getAgent());
        assertEquals("deepseek", caps.provider());
        assertTrue(caps.supportsTools());
        assertTrue(caps.supportsStream());
        assertTrue(caps.supportsStreamUsage());
        assertEquals(128_000, caps.contextWindow());
        assertTrue(caps.canResearch());
    }

    @Test
    @DisplayName("窗口小于下限时夹到 16000，而不是让运行时 400")
    void clampsTinyWindow() {
        AppProps.Agent cfg = new AppProps().getAgent();
        cfg.setContextWindow(4_000);
        assertEquals(ProviderCaps.MIN_CONTEXT_WINDOW, ProviderCaps.from(cfg).contextWindow());
    }

    @Test
    @DisplayName("不支持 tools ⇒ canResearch=false（硬门槛）")
    void toolsGateResearch() {
        AppProps.Agent cfg = new AppProps().getAgent();
        cfg.setSupportsTools(false);
        ProviderCaps caps = ProviderCaps.from(cfg);
        assertFalse(caps.canResearch());
        // 流式与 usage 只是增强项，不该影响「能不能开」
        assertTrue(caps.supportsStream());
    }

    @Test
    @DisplayName("不支持流式不影响 canResearch —— 只是没有逐字效果")
    void streamIsNotAGate() {
        AppProps.Agent cfg = new AppProps().getAgent();
        cfg.setSupportsStream(false);
        ProviderCaps caps = ProviderCaps.from(cfg);
        assertTrue(caps.canResearch());
        assertFalse(caps.supportsStream());
    }

    @Test
    @DisplayName("describe 一句话能读出关键项，排查时不用翻三个字段")
    void describeReadsWell() {
        AppProps.Agent cfg = new AppProps().getAgent();
        cfg.setProvider("hi-code");
        cfg.setSupportsStreamUsage(false);
        String s = ProviderCaps.from(cfg).describe();
        assertThat(s).contains("hi-code").contains("tools=yes").contains("usage=no").contains("ctx=128000");
    }

    @Test
    @DisplayName("provider 留空时给 unknown，不留空串")
    void blankProviderFallsBack() {
        AppProps.Agent cfg = new AppProps().getAgent();
        cfg.setProvider("   ");
        assertEquals("unknown", ProviderCaps.from(cfg).provider());
    }
}
