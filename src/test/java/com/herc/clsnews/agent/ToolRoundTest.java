package com.herc.clsnews.agent;

import com.herc.clsnews.agent.tool.ToolResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 一个工具轮的流水线：回灌请求 → 逐个执行 → 逐个回灌结果。
 *
 * <p>工具注册表被打桩：这里验的是「编排」，不是「工具本身查得对不对」
 * （后者在 {@code ToolRegistryTest} 与各工具自己的测试里）。
 */
class ToolRoundTest {

    private ToolRegistry registry;
    private ToolRound round;
    private Conversation conv;
    private Proc proc;

    @BeforeEach
    void setUp() {
        registry = mock(ToolRegistry.class);
        round = new ToolRound(registry);
        conv = Conversation.open("sys", null, "问");
        proc = new Proc(Proc.NOOP);
    }

    private static ResearchLlm.ToolCall call(String id, String name, String args) {
        return new ResearchLlm.ToolCall(id, name, args);
    }

    private static ResearchLlm.Turn wants(ResearchLlm.ToolCall... calls) {
        return new ResearchLlm.Turn("", List.of(calls), 10, 1, 10);
    }

    @Test
    @DisplayName("两个调用：一条 assistant + 两条 tool，引用 id 合并返回")
    void runsEveryCall() {
        when(registry.execute("search_news", "{\"q\":\"a\"}"))
                .thenReturn(new ToolResult("结果A", Set.of(1L, 2L), "搜「a」"));
        when(registry.execute("get_news", "{\"id\":3}"))
                .thenReturn(new ToolResult("结果B", Set.of(3L), "看 #3"));

        Set<Long> cited = round.run(
                wants(call("c1", "search_news", "{\"q\":\"a\"}"), call("c2", "get_news", "{\"id\":3}")),
                conv, proc);

        // system + user + assistant + 两条 tool
        List<ResearchLlm.Message> all = conv.all();
        assertThat(all).hasSize(5);
        assertThat(all.get(2).role()).isEqualTo("assistant");
        assertThat(all.get(2).toolCalls()).hasSize(2);
        assertThat(all.get(3).toolCallId()).isEqualTo("c1");
        assertThat(all.get(3).content()).isEqualTo("结果A");
        assertThat(all.get(4).toolCallId()).isEqualTo("c2");
        assertThat(all.get(4).content()).isEqualTo("结果B");

        assertThat(cited).containsExactlyInAnyOrder(1L, 2L, 3L);
        assertThat(proc.list()).hasSize(2);
        assertThat(proc.list().get(0).hint()).isEqualTo("搜「a」");
    }

    @Test
    @DisplayName("单个工具失败不打断本轮：错误文本照常回灌，后面的调用继续跑")
    void failedCallDoesNotAbortRound() {
        when(registry.execute("search_news", "bad"))
                .thenThrow(new IllegalArgumentException("q 不能为空"));
        when(registry.execute("get_news", "{\"id\":3}"))
                .thenReturn(new ToolResult("结果B", Set.of(3L), ""));

        Set<Long> cited = round.run(
                wants(call("c1", "search_news", "bad"), call("c2", "get_news", "{\"id\":3}")),
                conv, proc);

        List<ResearchLlm.Message> all = conv.all();
        // 第二条调用仍然执行、仍然回灌 —— 模型下一轮能看到「先错后对」
        assertThat(all).hasSize(5);
        assertThat(all.get(3).content()).isEqualTo("工具调用失败：q 不能为空");
        assertThat(all.get(4).content()).isEqualTo("结果B");

        // 失败的结果里不可能有可引用 id
        assertThat(cited).containsExactly(3L);

        assertThat(proc.list().get(0).value()).isEqualTo("search_news");
        assertThat(proc.list().get(0).hint()).isEqualTo("失败：q 不能为空");
    }

    @Test
    @DisplayName("工具没给 hint 时，步骤条退回「查「参数」」")
    void blankHintFallsBackToArguments() {
        when(registry.execute("news_stats", "{}"))
                .thenReturn(new ToolResult("共 123 条", Set.of(), "  "));

        round.run(wants(call("c1", "news_stats", "{}")), conv, proc);

        Step s = proc.list().get(0);
        assertThat(s.k()).isEqualTo("tool");
        assertThat(s.label()).isEqualTo("检索");
        assertThat(s.hint()).isEqualTo("查「{}」");
    }
}
