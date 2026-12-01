package com.herc.clsnews.agent;

import java.util.ArrayList;
import java.util.List;

/**
 * 一次提问的消息簿：往对话里加什么、按什么角色加，只有这一处。
 *
 * <p>抽出来不是为了少写几行 {@code messages.add}，而是这几条规则以前只靠注释守着，
 * 违反了要等到真实渠道报 400 才发现：
 * <ul>
 *   <li>历史记忆拼进**同一条** system —— 连续多条 system 在部分渠道上会被合并或报错</li>
 *   <li>催答提示是 user 消息 —— 它不是背景设定，混进 system 会改变整轮的语气</li>
 *   <li>{@code assistant(tool_calls)} 必须在本轮所有 tool 结果之前，且 tool 结果的
 *       {@code toolCallId} 与请求一一对应 —— 少一条、错一条，上游直接拒</li>
 * </ul>
 *
 * <p>它只管顺序与角色，不管内容：提示词正文在 {@code PromptComposer}，
 * 工具结果的文本在 {@code ToolResult}。
 */
public final class Conversation {

    private final List<ResearchLlm.Message> messages = new ArrayList<>();

    private Conversation() {
    }

    /**
     * 开场：system（带上本会话的历史）+ 本轮问题。
     *
     * @param system   基础提示词（角色、规则、工具清单）
     * @param memory   历史问答的渲染结果；为空则只用 {@code system}，不留分隔符
     * @param question 本轮问题（已 trim、已截断）
     */
    public static Conversation open(String system, ThreadMemory.Built memory, String question) {
        Conversation c = new Conversation();
        boolean hasMemory = memory != null && !memory.empty();
        c.messages.add(ResearchLlm.Message.system(hasMemory ? system + "\n\n" + memory.text() : system));
        c.messages.add(ResearchLlm.Message.user(question));
        return c;
    }

    /** 收束提示：只在收束轮加，且必须是 user。 */
    public Conversation nudge(String note) {
        messages.add(ResearchLlm.Message.user(note));
        return this;
    }

    /** 回灌模型的工具请求。正文为 null，只有 tool_calls。 */
    public Conversation toolCalls(List<ResearchLlm.ToolCall> calls) {
        messages.add(ResearchLlm.Message.assistantTools(calls));
        return this;
    }

    /** 回灌一条工具结果。{@code toolCallId} 必须是本轮请求里出现过的那个 id。 */
    public Conversation toolResult(String toolCallId, String text) {
        messages.add(ResearchLlm.Message.tool(toolCallId, text));
        return this;
    }

    /**
     * 交给模型客户端的快照。
     *
     * <p>返回副本而非内部列表：客户端把消息交给 HTTP 层后可能异步迭代，
     * 边发边往里加会踩 {@code ConcurrentModificationException}。
     */
    public List<ResearchLlm.Message> all() {
        return List.copyOf(messages);
    }

    public int size() {
        return messages.size();
    }
}
