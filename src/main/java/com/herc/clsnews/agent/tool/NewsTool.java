package com.herc.clsnews.agent.tool;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 工具的身份接口。存在的唯一理由是让 Spring 能把它们收集成一个 List，
 * 并且给「步骤条文案」和「提示词段落」两个附加物一个统一的挂载点 ——
 * 工具自己知道哪部分参数值得展示、自己在回答规则里占第几条，而 ToolRegistry 只知道 JSON。
 *
 * <p>真正被模型看到的名字、描述、参数 schema 由方法上的 {@code @Tool} / {@code @ToolParam}
 * 声明，不在这里重复一遍：同一件事写两处，早晚会漂。
 */
public interface NewsTool {

    /**
     * 步骤条上的一句话，比如「搜「英伟达」」。
     * 默认空串表示不值得单独描述，调用方会退回原始参数文本。
     */
    default String stepHint(JsonNode args) {
        return "";
    }

    /**
     * 本工具在系统提示词里的自我介绍，用于「回答规则」中需要单独立规矩的工具。
     *
     * <p>返回空串（默认）表示不需要单独段落：它的名字会被拼进模板里
     * 「你可以用工具（…）查电报」那一行。返回非空时反过来 —— 自己成段，
     * 且不再出现在那一行里，避免同一件事说两遍。
     *
     * <p>段落按注册顺序（{@code @Order}）依次追加在模板末尾，因此编号（第 7 条、第 8 条…）
     * 必须由写这段文字的人保证连续：编号跳号模型会以为是缺失的信息。
     */
    default String promptSection() {
        return "";
    }

    /**
     * 是否能只用 {@code GET /api/**} 复刻。
     *
     * <p>{@code tools/mcp/cls-mcp.mjs} 是独立进程，只允许走只读 HTTP 白名单。
     * 依赖向量库、内存状态这类进程内能力的工具返回 false —— 否则 MCP 会对外宣告一个
     * 自己根本调不动的工具，模型一调就是「未知工具」。
     */
    default boolean httpExposed() {
        return true;
    }
}
