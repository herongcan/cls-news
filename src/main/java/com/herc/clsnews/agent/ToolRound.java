package com.herc.clsnews.agent;

import com.herc.clsnews.agent.tool.ToolResult;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 一个工具轮：把模型这一轮要的调用全部执行完，并按协议把结果回灌进对话。
 *
 * <p>原来的写法把「执行」「异常兜底」「记步骤」「收集引用 id」「回灌消息」叠在
 * {@code AgentResearchService} 的 if 分支里，任何一处顺序写反都要整条链路才看得出。
 * 这里把它们固定成一条流水线：
 * <ol>
 *   <li>先回灌 {@code assistant(tool_calls)} —— 必须在本轮所有 tool 结果之前</li>
 *   <li>逐个执行；**单个失败不中断本轮**，错误文本当作正常结果回灌，让模型自己改参数</li>
 *   <li>每个调用恰好回灌一条 tool 消息，id 用它自己的</li>
 * </ol>
 *
 * <p>「不中断」是刻意的：一个工具参数写错就把整轮废掉，模型连改的机会都没有，
 * 而它下一轮通常能自己修好（把它自己写的 JSON 和错误信息一起看到就够了）。
 */
public final class ToolRound {

    private final ToolRegistry tools;

    public ToolRound(ToolRegistry tools) {
        this.tools = tools;
    }

    /**
     * 执行一轮，并把过程与结果写进对话。
     *
     * @param turn 模型这一轮的回复（{@code wantsTools()} 为真才会走到这里）
     * @param conv 对话簿，按顺序追加 assistant 与 tool 消息
     * @param proc 步骤条，给前端看「查了什么 / 哪条失败」
     * @return 本轮工具返回过的所有 id，调用方并入引用白名单
     */
    public Set<Long> run(ResearchLlm.Turn turn, Conversation conv, Proc proc) {
        conv.toolCalls(turn.toolCalls());
        Set<Long> cited = new LinkedHashSet<>();
        for (ResearchLlm.ToolCall call : turn.toolCalls()) {
            Outcome o = execute(call, proc);
            cited.addAll(o.ids());
            conv.toolResult(call.id(), o.text());
        }
        return cited;
    }

    /** 单条调用：成功取三份数据，失败把错误包成文本。两者都要在步骤条上留一行。 */
    private Outcome execute(ResearchLlm.ToolCall call, Proc proc) {
        try {
            ToolResult r = tools.execute(call.name(), call.arguments());
            // hint 为空时退回「查「参数」」：步骤条上没有一行是空的，否则看着像卡住了
            proc.add(new Step("tool", "检索", call.name(),
                    r.stepHint().isBlank() ? "查「" + call.arguments() + "」" : r.stepHint()));
            return new Outcome(r.text(), r.citedIds());
        } catch (Exception e) {
            proc.add(new Step("tool", "检索", call.name(), "失败：" + e.getMessage()));
            // 失败的结果里不可能有可引用 id：不往白名单里塞任何东西
            return new Outcome("工具调用失败：" + e.getMessage(), Set.of());
        }
    }

    record Outcome(String text, Set<Long> ids) {
    }
}
