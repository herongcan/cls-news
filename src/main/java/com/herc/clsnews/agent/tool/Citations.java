package com.herc.clsnews.agent.tool;

import org.springframework.ai.chat.model.ToolContext;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 引用 id 的传递通道：工具方法写、ToolRegistry 读。
 *
 * <p>为什么走 {@link ToolContext} 而不是让工具返回一个对象：{@code @Tool} 方法的返回值会被
 * 框架直接序列化成给模型看的文本，返回 record 的话模型看到的是 JSON，工具输出就变味了。
 * ToolContext 是框架提供的「不经过模型」的旁路，正好放这种元数据。
 *
 * <p>放进去的是**一个可变的 Set 引用**，不是往 Map 里反复 put：
 * 框架可能对 Map 做不可变包装，但拿到的 Set 仍是同一个对象，侧信道才稳定。
 */
public final class Citations {

    static final String KEY = "citedIds";

    private Citations() {
    }

    /** 在调用前建一个空的收集器，塞进上下文。 */
    public static Set<Long> sink() {
        return new LinkedHashSet<>();
    }

    public static ToolContext contextWith(Set<Long> sink) {
        return new ToolContext(Map.of(KEY, sink));
    }

    @SuppressWarnings("unchecked")
    public static void add(ToolContext ctx, Collection<Long> ids) {
        if (ctx == null || ids == null || ids.isEmpty()) {
            return;
        }
        Object sink = ctx.getContext().get(KEY);
        if (sink instanceof Set<?> set) {
            ((Set<Long>) set).addAll(ids);
        }
    }
}
