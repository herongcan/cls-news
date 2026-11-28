package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.support.TestDb;
import com.herc.clsnews.store.NewsStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * research（自由提问）编排的分支测试，全部假模型 + 真 ToolRegistry（打真库）。
 *
 * <p>要钉死的核心是「循环的安全网」：
 * <ol>
 *   <li>模型决定调工具 → 工具真执行 → 结果回灌 → 模型再答，这一整条链路走得通</li>
 *   <li>模型引用了它没查到的 id → 被白名单剥掉（防编造）</li>
 *   <li>模型连续无进展 → 中止，不无限烧 token</li>
 *   <li>轮数上限：到 {@value AgentResearchService#MAX_TOOL_ROUNDS} 轮封顶</li>
 * </ol>
 *
 * <p>假模型只控制「回 tool_calls 还是回正文」，工具是真跑 SQLite 的 —— 这样
 * 「引用白名单」才有真实的 id 可验。
 */
class AgentResearchServiceTest {

    @TempDir
    Path tmp;

    private JdbcTemplate jdbc;
    private AppProps props;
    private FakeResearchLlm llm;
    private AgentResearchService service;
    private NewsStore newsStore;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(tmp);
        props = new AppProps();
        props.getAgent().setEnabled(true);
        props.getAgent().setDailyCap(100);
        newsStore = new NewsStore(jdbc);
        llm = new FakeResearchLlm();
        service = new AgentResearchService(new AgentRunStore(jdbc), llm,
                new ToolRegistry(newsStore, new ObjectMapper()), props, new ObjectMapper());
    }

    private long seed(String title) {
        return TestDb.insert(jdbc, "item-" + System.nanoTime(), title,
                "正文内容", System.currentTimeMillis() / 1000);
    }

    /**
     * 多轮工具调用：模型先调 search_news，工具返回真实结果，模型再引用那个 id 回答。
     * 结果必须有那个 id 的引用，且落库为 kind=research。
     */
    @Test
    @DisplayName("多轮工具调用：模型查到的 id 能进引用")
    void toolRoundTripYieldsCitation() {
        long id = seed("英伟达发布新芯片");
        // 第一轮调 search_news，第二轮给正文（引用 [[id]]）
        llm.script(List.of(
                tools("search_news", "{\"q\":\"英伟达\"}"),
                answer("英伟达最近发布了新芯片 [[%d]]".formatted(id))
        ));

        AgentResearchService.Result r = service.ask("英伟达最近有什么消息", null, "tester", null, Proc.NOOP);

        assertEquals("succeeded", r.status());
        assertThat(r.answer().refs()).contains(id);
        assertEquals(1, r.rounds());
        // 落库为 research，且能读回
        var row = new AgentRunStore(jdbc).findById(r.runId()).orElseThrow();
        assertEquals("research", row.kind());
    }

    /**
     * 正文要按增量推给 sink，而不是等整个 Turn 返回。
     *
     * <p>这条测的是「编排层有没有把 delta 口接上」—— 假模型把一次回答拆成两段回调，
     * sink 必须收到两段不同时间的文本；只收到一段（或一段都没有）说明还在走非流式那条路。
     */
    @Test
    @DisplayName("正文按增量推给 sink")
    void streamsAnswerDeltas() {
        long id = seed("英伟达发布新芯片");
        llm.script(List.of(
                tools("search_news", "{\"q\":\"英伟达\"}"),
                answer("英伟达发布了新芯片，这是结论 [[%d]]".formatted(id))
        ));

        List<String> deltas = new ArrayList<>();
        Proc.Sink sink = new Proc.Sink() {
            @Override
            public void step(Step s) {
            }

            @Override
            public void delta(String chunk) {
                deltas.add(chunk);
            }
        };

        AgentResearchService.Result r = service.ask("英伟达最近有什么消息", null, "tester", null, sink);

        assertEquals("succeeded", r.status());
        // 工具轮没有正文，所以只有第二轮那两段；拼起来的增量必须等于落库的正文
        // （正文里仍保留 [[id]] 标记 —— 剥离是前端渲染时做的）
        assertEquals(2, deltas.size());
        assertEquals(r.answer().text(), String.join("", deltas));
    }

    /**
     * 模型引用了它没查到的 id：白名单剥掉，不留进 refs。
     */
    @Test
    @DisplayName("引用没查到的 id 被剥掉")
    void fabricatedCitationStripped() {
        long real = seed("英伟达发布新芯片");
        long fake = 999999;
        llm.script(List.of(
                tools("search_news", "{\"q\":\"英伟达\"}"),
                answer("英伟达有新动作 [[%d]]，还有别的事 [[%d]]".formatted(real, fake))
        ));

        AgentResearchService.Result r = service.ask("英伟达最近有什么消息", null, "tester", null, Proc.NOOP);

        assertThat(r.answer().refs()).contains(real);
        assertThat(r.answer().refs()).doesNotContain(fake);
    }

    /**
     * 模型连续无进展（不回工具也不回正文）：中止，不无限循环。
     *
     * <p>轮数从 2 变成 3：连续两轮空 ⇒ 跳出循环，但还要走一次「无工具强制作答」
     * （见 {@code FORCE_ANSWER_HARD}）—— 那一次不是检索，是最后一次逼它说话。
     */
    @Test
    @DisplayName("连续无进展则中止")
    void stallsAreCapped() {
        llm.script(List.of(
                new ResearchLlm.Turn("", List.of(), 10, 1, 10),
                new ResearchLlm.Turn("", List.of(), 10, 1, 10)
        ));

        assertThrows(AgentException.class,
                () -> service.ask("测试", null, "tester", null, Proc.NOOP));
        // 两次空转 + 一次兜底逼问，绝不会跑到 MAX_TOOL_ROUNDS 之后还在循环
        assertThat(llm.callCount()).isLessThanOrEqualTo(3);
    }

    /**
     * 轮数上限：模型一直要调工具，到 {@value AgentResearchService#MAX_TOOL_ROUNDS} 轮封顶，
     * 最后一轮<b>不带工具</b>，逼它把已经查到的写成正文。
     *
     * <p>这是 2026-11-28「英伟达最近怎么了」被判拒答的那个 bug：以前最后一轮仍然带着
     * tools，模型继续回 tool_calls、content 为空，于是明明查了三轮却一个字都没写出来。
     */
    @Test
    @DisplayName("工具调用轮数封顶，最后一轮不带工具")
    void toolRoundsCapped() {
        // 前 3 轮要工具（占满额度），第 4 轮给最终答案
        llm.script(List.of(
                tools("search_news", "{\"q\":\"a\"}"),
                tools("search_news", "{\"q\":\"b\"}"),
                tools("search_news", "{\"q\":\"c\"}"),
                answer("查了三轮，最终结论")
        ));

        AgentResearchService.Result r = service.ask("查东西", null, "tester", null, Proc.NOOP);

        assertEquals(AgentResearchService.MAX_TOOL_ROUNDS, r.rounds());
        assertThat(r.answer().text()).contains("最终结论");
        // 关键断言：收束那一轮 tools 必须是 null，否则模型会继续要工具
        assertThat(llm.lastTools()).isNull();
    }

    /**
     * 渠道声明不支持 function calling：一分钱都不该花，直接拒。
     *
     * <p>这条钉的是「不降级」这个决定。把工具说明塞进 prompt 让模型输出 JSON（伪调用）
     * 看起来也能跑，但模型会编造查询结果 —— 那比拒答严重得多。
     */
    @Test
    @DisplayName("渠道不支持 tools 时直接拒，不跑循环")
    void rejectsWhenProviderHasNoTools() {
        props.getAgent().setSupportsTools(false);
        AgentResearchService noTools = new AgentResearchService(
                new AgentRunStore(jdbc), llm, new ToolRegistry(newsStore, new ObjectMapper()),
                props, new ObjectMapper());

        AgentException e = assertThrows(AgentException.class,
                () -> noTools.ask("测试", null, "tester", null, Proc.NOOP));
        assertEquals(503, e.status());
        assertEquals("PROVIDER_NO_TOOLS", e.code());
        // 关键：没进循环、没落库、没调模型
        assertEquals(0, llm.callCount());
        // 开流前的门也要拦住（SSE 一开流就 200 了，之后只能塞事件里）
        assertThrows(AgentException.class, () -> noTools.preflight("tester", null));
    }

    /**
     * 收束轮仍然空手（模型把 tool_calls 当正文回）：再逼一次，仍要出回答。
     */
    @Test
    @DisplayName("收束轮空手时兜底逼问")
    void forcedAnswerFallback() {
        llm.script(List.of(
                tools("search_news", "{\"q\":\"a\"}"),
                tools("search_news", "{\"q\":\"b\"}"),
                tools("search_news", "{\"q\":\"c\"}"),
                new ResearchLlm.Turn("", List.of(), 10, 1, 10),
                answer("兜底之后给出的结论")
        ));

        AgentResearchService.Result r = service.ask("查东西", null, "tester", null, Proc.NOOP);

        assertThat(r.answer().text()).contains("兜底之后给出的结论");
        assertThat(llm.callCount()).isEqualTo(5);
    }

    /** 空问题直接 400，不落库。 */
    @Test
    @DisplayName("空问题 400")
    void emptyQuestionRejected() {
        assertThrows(AgentException.class, () -> service.ask("  ", null, "tester", null, Proc.NOOP));
        assertThat(llm.callCount()).isZero();
    }

    // ---------------------------------------------------------------- Step 3 会话记忆

    /**
     * 追问的核心：上一轮的问题、结论、引用都要进 system，而且那个 id 还能继续被引用。
     *
     * <p>「历史引用进白名单」这一条尤其关键：模型答对了「那第二条说的是 XX」，
     * 但如果上一轮的 id 不在白名单里，{@code [[1201]]} 会被剥成裸文本 ——
     * 用户看到的是一个不能点的编号，会以为模型在编。
     */
    @Test
    @DisplayName("追问：上一轮问答进 system，历史引用不被剥")
    void followUpSeesHistoryAndKeepsRefs() {
        long id = seed("英伟达发布新芯片");
        // 首问必须真的检索一次 —— 模型不知道库里有啥。直接引用一个没查过的 id，
        // 会被白名单剥掉，落库的 refs 就是空的，后面的「历史引用」也就无从谈起
        llm.script(List.of(
                tools("search_news", "{\"q\":\"英伟达\"}"),
                answer("英伟达发布了新芯片 [[%d]]。".formatted(id))));
        AgentResearchService.Result first =
                service.ask("英伟达最近有什么消息", null, "tester", null, Proc.NOOP);
        assertThat(first.threadId()).isNotBlank();

        // 第二问不再检索，直接引用上一轮那条 —— 这正是「那第二条呢」的形态
        llm.script(List.of(answer("上面那条说的是新芯片 [[%d]]。".formatted(id))));
        AgentResearchService.Result second =
                service.ask("那第二条呢", first.threadId(), "tester", null, Proc.NOOP);

        String sys = llm.lastSystem();
        assertThat(sys).contains("本会话此前的提问记录");
        assertThat(sys).contains("英伟达最近有什么消息");
        assertThat(sys).contains(String.valueOf(id));
        assertThat(second.answer().refs()).containsExactly(id);
        assertThat(second.threadId()).isEqualTo(first.threadId());
    }

    @Test
    @DisplayName("同一会话的第二问用 parent_run_id 串到上一轮")
    void followUpRecordsParent() {
        long id = seed("某条新闻");
        llm.script(List.of(answer("答一 [[%d]]。".formatted(id))));
        var first = service.ask("第一问", null, "tester", null, Proc.NOOP);

        llm.script(List.of(answer("答二。")));
        var second = service.ask("第二问", first.threadId(), "tester", null, Proc.NOOP);

        String parent = jdbc.queryForObject(
                "SELECT parent_run_id FROM agent_run WHERE id = ?", String.class, second.runId());
        assertThat(parent).isEqualTo(first.runId());
    }

    @Test
    @DisplayName("不带 threadId 就是新会话：看不到上一轮，也不会互相污染")
    void separateThreadsDoNotLeak() {
        long id = seed("某条新闻");
        llm.script(List.of(answer("答一 [[%d]]。".formatted(id))));
        var first = service.ask("第一问", null, "tester", null, Proc.NOOP);

        llm.script(List.of(answer("答二。")));
        var second = service.ask("第二问", null, "tester", null, Proc.NOOP);

        assertThat(second.threadId()).isNotEqualTo(first.threadId());
        assertThat(llm.lastSystem()).doesNotContain("第一问");
    }

    @Test
    @DisplayName("失败的那轮不进记忆：它没有可信的结论和引用")
    void failedRunsAreIgnored() {
        long id = seed("某条新闻");
        // 第一轮：模型连续空手 → 中止失败
        llm.script(List.of(new ResearchLlm.Turn("", List.of(), 10, 1, 10)));
        assertThrows(AgentException.class,
                () -> service.ask("注定失败的问题", "t1", "tester", null, Proc.NOOP));

        // 同一会话再问：记忆里不该出现那个失败的问题
        llm.script(List.of(answer("答二 [[%d]]。".formatted(id))));
        service.ask("第二问", "t1", "tester", null, Proc.NOOP);
        assertThat(llm.lastSystem()).doesNotContain("注定失败的问题");
    }

    // ---------------------------------------------------------------- 假模型

    static ResearchLlm.Turn tools(String name, String args) {
        return new ResearchLlm.Turn("", List.of(new ResearchLlm.ToolCall("c1", name, args)), 10, 1, 10);
    }

    static ResearchLlm.Turn answer(String text) {
        return new ResearchLlm.Turn(text, List.of(), 10, 5, 10);
    }

    /** 按脚本逐次返回的假模型：第一次 chat 返回脚本[0]，第二次返回脚本[1]，以此类推。 */
    static final class FakeResearchLlm implements ResearchLlm {
        private final List<Turn> script = new ArrayList<>();
        private int calls = 0;
        /** 最近一次调用收到的 tools；null 表示「这一轮不给工具」= 收束轮 */
        private JsonNode lastTools;
        /** 最近一次调用收到的完整消息列表，用来断言 system 里到底拼了什么 */
        private List<Message> lastMessages;

        void script(List<Turn> s) {
            script.clear();
            script.addAll(s);
        }

        int callCount() {
            return calls;
        }

        JsonNode lastTools() {
            return lastTools;
        }

        List<Message> lastMessages() {
            return lastMessages;
        }

        /** 这一轮 system 的全文，断言会话记忆用 */
        String lastSystem() {
            return lastMessages == null || lastMessages.isEmpty()
                    ? "" : String.valueOf(lastMessages.get(0).content());
        }

        @Override
        public Turn chat(List<Message> messages, JsonNode tools) {
            calls++;
            lastTools = tools;
            lastMessages = List.copyOf(messages);
            if (script.isEmpty()) {
                return answer("默认回答");
            }
            Turn t = script.get(Math.min(calls - 1, script.size() - 1));
            return t;
        }

        /**
         * 流式重载：把这一轮的正文拆成两段回调，模拟「边生成边到」。
         *
         * <p>计数与 lastTools 仍走上面的 {@link #chat(List, JsonNode)}，
         * 否则两条路径各记一次，callCount 会翻倍。
         */
        @Override
        public Turn chat(List<Message> messages, JsonNode tools, Consumer<String> onDelta) {
            Turn t = chat(messages, tools);
            String c = t.content();
            if (c != null && !c.isEmpty()) {
                int mid = Math.max(1, c.length() / 2);
                onDelta.accept(c.substring(0, mid));
                onDelta.accept(c.substring(mid));
            }
            return t;
        }

        @Override
        public boolean ready() {
            return true;
        }

        @Override
        public String modelName() {
            return "fake";
        }
    }
}
