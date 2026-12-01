package com.herc.clsnews.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 消息簿的秩序：角色、顺序、配对。
 *
 * <p>这几条错了不会在本地报错，要等真实渠道 400 —— 所以哪怕只是
 * {@code messages.add} 的一行包装，也得有测试守着。
 */
class ConversationTest {

    private static final String SYSTEM = "你是电报助手";

    @Test
    @DisplayName("历史记忆拼进同一条 system，不额外开第二条")
    void memoryGoesIntoSingleSystem() {
        ThreadMemory.Built memory = new ThreadMemory.Built("本会话此前的提问记录：…", Set.of(7L), 1);

        Conversation conv = Conversation.open(SYSTEM, memory, "那第二条呢");
        List<ResearchLlm.Message> all = conv.all();

        assertThat(all).hasSize(2);
        assertThat(all.get(0).role()).isEqualTo("system");
        assertThat(all.get(0).content()).isEqualTo(SYSTEM + "\n\n" + memory.text());
        assertThat(all.get(1).role()).isEqualTo("user");
        assertThat(all.get(1).content()).isEqualTo("那第二条呢");
        // 关键：整份对话只有一条 system。多一条在部分渠道上会被合并或直接报错
        assertThat(all.stream().filter(m -> "system".equals(m.role()))).hasSize(1);
    }

    @Test
    @DisplayName("没有历史就不留分隔符：system 与原文逐字相同")
    void emptyMemoryLeavesSystemUntouched() {
        Conversation conv = Conversation.open(SYSTEM, new ThreadMemory.Built("", Set.of(), 0), "问");
        assertThat(conv.all().get(0).content()).isEqualTo(SYSTEM);
    }

    @Test
    @DisplayName("催答提示是 user，不是 system")
    void nudgeIsUser() {
        Conversation conv = Conversation.open(SYSTEM, null, "问").nudge("请直接输出正文");
        ResearchLlm.Message last = conv.all().get(2);
        assertThat(last.role()).isEqualTo("user");
        assertThat(last.content()).isEqualTo("请直接输出正文");
    }

    @Test
    @DisplayName("assistant(tool_calls) 在前，tool 结果在后，id 一一对应")
    void toolCallsBeforeResults() {
        ResearchLlm.ToolCall a = new ResearchLlm.ToolCall("c1", "search_news", "{\"q\":\"a\"}");
        ResearchLlm.ToolCall b = new ResearchLlm.ToolCall("c2", "get_news", "{\"id\":2}");

        Conversation conv = Conversation.open(SYSTEM, null, "问")
                .toolCalls(List.of(a, b))
                .toolResult(a.id(), "结果A")
                .toolResult(b.id(), "结果B");

        List<ResearchLlm.Message> all = conv.all();
        assertThat(all).hasSize(5);

        ResearchLlm.Message assistant = all.get(2);
        assertThat(assistant.role()).isEqualTo("assistant");
        assertThat(assistant.content()).isNull();
        assertThat(assistant.toolCalls()).containsExactly(a, b);

        assertThat(all.get(3).role()).isEqualTo("tool");
        assertThat(all.get(3).toolCallId()).isEqualTo("c1");
        assertThat(all.get(3).content()).isEqualTo("结果A");
        assertThat(all.get(4).toolCallId()).isEqualTo("c2");
        assertThat(all.get(4).content()).isEqualTo("结果B");
    }

    @Test
    @DisplayName("all() 是快照：后续追加不影响已取出的列表，外部也改不动它")
    void allIsSnapshot() {
        Conversation conv = Conversation.open(SYSTEM, null, "问");
        List<ResearchLlm.Message> snap = conv.all();

        conv.nudge("再来一句");

        assertThat(snap).hasSize(2);
        assertThat(conv.all()).hasSize(3);
        assertThatThrownBy(() -> conv.all().add(ResearchLlm.Message.user("x")))
                .isInstanceOf(UnsupportedOperationException.class);
    }
}
