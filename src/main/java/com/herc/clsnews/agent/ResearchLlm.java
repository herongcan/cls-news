package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.function.Consumer;

/**
 * 自由提问（research）用的模型接口。
 *
 * <p><b>为什么不是「一批材料进、几条结论出」那种简单接口</b>：research 要的是
 * 「多轮、带工具、模型自主决定查什么」——消息列表是累进的
 * （system → user → assistant(tool_calls) → tool → assistant…），
 * 返回要么是最终文本、要么是一组要执行的工具调用。简单接口装不下这个控制流。
 *
 * <p><b>和 {@code ChatProvider} SPI 的关系</b>：Step 2 第一期把 deepseek 实现写死，
 * 供应商抽象（换 provider 只改配置）是后续阶段。这里先把调用形态定清楚，
 * 免得将来做 SPI 时又得改一轮。
 */
public interface ResearchLlm {

    /**
     * 一次多轮调用。带上工具定义，模型返回「该调哪些工具」或「最终回答」。
     *
     * @param messages 累进的消息列表。调用方负责把工具结果作为 {@code role=tool} 回灌，
     *                 把模型的 tool_calls 作为 {@code role=assistant} 回灌
     * @param tools    工具的 function-calling 定义（{@link ToolRegistry#toolsSchema()}）。
     *                 <b>传 null = 这一轮不给工具</b>，用于轮数用尽后的「收束作答」——
     *                 不把选项拿掉，模型会一直想再查一次，正文永远是空的
     * @return 一轮的结果：要么有 {@code content}（模型认为已经可以回答），
     *         要么有 {@code toolCalls}（模型还想查）
     */
    Turn chat(List<Message> messages, JsonNode tools) throws Exception;

    /**
     * 同上，但把正文<b>边生成边回调</b>。
     *
     * <p><b>为什么默认实现直接退化成非流式</b>：不是所有实现都值得支持流式
     * （测试替身、将来的非 chat 类 provider）。接口给一个默认方法，它们一行都不用改，
     * 只是界面没有逐字效果。真正要流式的实现覆盖这个重载即可。
     *
     * @param onDelta 每生成一小段正文回调一次。回调里<b>不要</b>做耗时操作 ——
     *                它在读 socket 的同一个线程上，堵住就等于让模型那边等着
     * @return 与 {@link #chat(List, JsonNode)} 同构；区别只是此时已经回调过若干次
     */
    default Turn chat(List<Message> messages, JsonNode tools, Consumer<String> onDelta) throws Exception {
        return chat(messages, tools);
    }

    /**
     * 真调一次模型，核对「这个渠道到底支不支持 function calling」。
     *
     * <p><b>为什么要专门一个探针</b>：{@code ProviderCaps} 是配置里写的声明，声明可能过期 ——
     * 换了中转、换了模型、渠道悄悄降级，配置不会自己变。而 function calling 一旦不可用，
     * 自由提问的症状是「模型乱答一通、引用全是编的」，不是报错，很难从现象倒推原因。
     * 探针把这件事变成一次主动的、花 1 分钱就能拿到的确定答案。
     *
     * <p><b>默认返回 null</b>：不是所有实现都值得支持（测试替身、非 HTTP 的 provider）。
     * 它们不实现这个方法，接口调用方拿到 null 就当「没有探针能力」，不报错。
     *
     * <p>注意：这个方法是<b>要花钱的</b>，绝不能在 GET 里顺手调 —— 只有显式 POST 才跑。
     */
    default ProviderProbe probeTools() {
        return null;
    }

    /**
     * 最近一次 {@link #probeTools()} 的结果；没探过（或这个实现不支持探针）返回 null。
     *
     * <p>和 {@code probeTools()} 分开的理由：GET 类接口要能反复打、0 成本，
     * 它读的是这个缓存值，绝不能顺手触发一次真实调用。
     */
    default ProviderProbe lastProbe() {
        return null;
    }

    /** key 配好了才为 true。 */
    boolean ready();

    String modelName();

    /**
     * 一轮调用的产物。
     *
     * @param content   最终文本；模型决定调工具时为空串
     * @param toolCalls 要执行的工具调用；模型决定回答时为空列表
     * @param tokensIn  输入 token
     * @param tokensOut 输出 token
     * @param latencyMs 耗时
     */
    record Turn(String content, List<ToolCall> toolCalls,
                int tokensIn, int tokensOut, long latencyMs) {
        public boolean wantsTools() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }

    /** 模型要执行的一个工具调用。 */
    record ToolCall(String id, String name, String arguments) {
    }

    /**
     * 消息列表里的一项。
     *
     * @param role      system / user / assistant / tool
     * @param content   文本内容（tool 角色时是工具返回的结果文本）
     * @param toolCalls 仅 assistant 角色用：模型上一轮要调的工具
     * @param toolCallId 仅 tool 角色用：对应 assistant 里哪个 tool_call
     */
    record Message(String role, String content, List<ToolCall> toolCalls, String toolCallId) {

        public static Message system(String content) {
            return new Message("system", content, null, null);
        }

        public static Message user(String content) {
            return new Message("user", content, null, null);
        }

        /** assistant 带 tool_calls（模型决定查东西）。 */
        public static Message assistantTools(List<ToolCall> calls) {
            return new Message("assistant", null, calls, null);
        }

        /** tool 回灌结果。 */
        public static Message tool(String toolCallId, String result) {
            return new Message("tool", result, null, toolCallId);
        }
    }
}
