package com.herc.clsnews.agent;

import java.time.Instant;

/**
 * 一次渠道探针的结果：这次「真调一次模型」到底看到了什么。
 *
 * <p><b>为什么要有三态的 {@code toolsSupported}</b>：能区分三种情况比一个 boolean 有用得多。
 * <ul>
 *   <li>{@code TRUE} —— 模型确实回了 {@code tool_calls}，function calling 可用</li>
 *   <li>{@code FALSE} —— 对端明确拒了这个字段（400 里带 tools/function 字样）</li>
 *   <li>{@code null} —— HTTP 200，但模型选择直接说话没调工具。<b>这不等于不支持</b>：
 *       小模型经常不听话。把它记成 false 会导致「明明能用却被判死」，所以留空并写进 note</li>
 * </ul>
 *
 * @param ok             探针本身跑通了没有（连通 + 鉴权 + 能解析响应）
 * @param toolsSupported 三态结论，见上
 * @param latencyMs      端到端耗时，用来判断「是不是慢到该换渠道」
 * @param model          探针实际打的模型名
 * @param note           人能读的一句话。失败时是错误摘要，成功时说明观察到了什么
 * @param at             探测时间（epoch 秒），界面上要显示「这个结论有多旧」
 */
public record ProviderProbe(
        boolean ok,
        Boolean toolsSupported,
        long latencyMs,
        String model,
        String note,
        long at) {

    /** 探针没跑过：GET /api/agent/provider 在没人按过「探测」时给这个。 */
    public static ProviderProbe never() {
        return new ProviderProbe(false, null, 0, "", "还没探测过（POST /api/agent/provider/probe 触发，约 1 分钱）", 0);
    }

    /** 探针连不上 / 没 key：确实跑失败了，和「没跑过」要分开。 */
    public static ProviderProbe failed(String model, long latencyMs, String note) {
        return new ProviderProbe(false, null, latencyMs, model, note, now());
    }

    public static ProviderProbe done(String model, long latencyMs, Boolean tools, String note) {
        return new ProviderProbe(true, tools, latencyMs, model, note, now());
    }

    /** 探针跑通了，但对端明确拒绝 tools —— 结论是「不支持」，不是「没探成」。 */
    public static ProviderProbe rejected(String model, long latencyMs, String note) {
        return new ProviderProbe(true, Boolean.FALSE, latencyMs, model, note, now());
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }
}
