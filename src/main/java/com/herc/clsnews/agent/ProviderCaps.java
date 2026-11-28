package com.herc.clsnews.agent;

import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 供应商能力声明：这个模型能干什么、不能干什么。
 *
 * <p><b>为什么需要它，而不是「反正都是 OpenAI 兼容接口」</b>：协议兼容不等于能力相同。
 * 真实踩过/见过三类差异：
 * <ul>
 *   <li><b>不支持 function calling</b> —— 有的中转只为普通对话开了 tools 字段，传了直接 400，
 *       有的收下但不返回 {@code tool_calls}。这时自由提问必须<b>当场拒</b>，不能降级成
 *       「把工具说明塞进 prompt 让模型输出 JSON」—— 那是伪调用，模型会编造查询结果。</li>
 *   <li><b>不支持流式 / 不支持流式 usage</b> —— 少数渠道只认最小字段集，或者末尾不给 usage。
 *       前者要退回整包（界面没有逐字效果，但功能对）；后者要按字数估算 token，
 *       否则「输出 token 决定耗时」这条统计会失真。</li>
 *   <li><b>上下文窗口差异</b> —— 128k / 32k / 8k 都见过。工具返回是成段的标题清单，
 *       窗口小的渠道必须先掐内容预算，否则第 2 轮就 400。</li>
 * </ul>
 *
 * <p><b>为什么是配置驱动而不是运行时探测</b>：探测要花钱、要在启动链路上等网络。
 * 配置是确定的、可 review 的，写在 {@code application.yml} 里，换渠道时人知道自己在改什么。
 * 运行时探针只作为<b>可选</b>的核对手段（见 {@link ProviderProbe}），默认不跑。
 *
 * <p>本类只描述能力，不做任何决策。要不要降级、要不要拒答，由调用方按字段自己判断 ——
 * 把策略塞进能力对象，最后会变成一堆 {@code if (caps.isXxx() && !somethingElse)}。
 */
public record ProviderCaps(
        /** 供应商标签，只用于日志与 health 展示。协议约定都是 OpenAI {@code /chat/completions} 兼容 */
        String provider,
        /** 是否支持 function calling。false ⇒ 自由提问直接 503，不降级成伪调用 */
        boolean supportsTools,
        /** 是否支持 SSE 流式。false ⇒ 整包返回，只是没有逐字效果 */
        boolean supportsStream,
        /** 流式响应末尾是否带 usage（{@code stream_options.include_usage}） */
        boolean supportsStreamUsage,
        /** 上下文窗口（token）。用于工具返回的字符预算与输入硬闸的下限 */
        int contextWindow,
        /** 单次输出上限（token），来自 {@code app.agent.max-tokens-out} */
        int maxOutputTokens) {

    private static final Logger log = LoggerFactory.getLogger(ProviderCaps.class);

    /**
     * 窗口下限。
     *
     * <p>低于这个数，自由提问基本没法用：system + 问题 + 3 轮工具结果（每轮最多 8000 字符，
     * 约 4–5k token）轻松过万。配得更小不算"能用"，只会让每轮都在 400 边缘试探，
     * 所以这里直接夹到下限并 WARN，而不是让它在运行时炸。
     */
    public static final int MIN_CONTEXT_WINDOW = 16_000;

    /** 从配置构建。字段全部有默认值，换渠道时只需要改真正不同的那几项。 */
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

    /**
     * 自由提问能不能开。
     *
     * <p>只有 tools 是硬门槛：没有它就没有「模型自己决定查什么」，也就没有 Step 2。
     * 流式和 usage 都是增强项，缺了功能照样对，只是观感和统计打折。
     */
    public boolean canResearch() {
        return supportsTools;
    }

    /** 给 health / 日志用的一句话，避免每次拼字符串拼错格式。 */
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
