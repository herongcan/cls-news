package com.herc.clsnews.agent;

import com.herc.clsnews.error.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.agent.tool.GetNewsTool;
import com.herc.clsnews.agent.tool.LatestNewsTool;
import com.herc.clsnews.agent.tool.NewsStatsTool;
import com.herc.clsnews.agent.tool.NewsToolRenderer;
import com.herc.clsnews.agent.tool.RelatedNewsTool;
import com.herc.clsnews.agent.tool.SearchNewsTool;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.metrics.AiMetrics;
import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.support.TestDb;
import com.herc.clsnews.store.NewsStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import static org.mockito.Mockito.mock;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestViews;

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
                registry(), composer(registry()), props, new ObjectMapper(), new AgentGate(props),
                TestClock.cst(), metrics());
    }

    /** 每个用例一个独立 registry：计数是累加的，共用一个会让断言互相污染。 */
    private static AiMetrics metrics() {
        return new AiMetrics(new SimpleMeterRegistry());
    }

    /** 四个必装工具。语义检索那条单独在 ToolRegistryTest 里覆盖，这里不需要 RAG。 */
    private ToolRegistry registry() {
        NewsToolRenderer renderer = new NewsToolRenderer(TestClock.cst(), TestViews.factory());
        return new ToolRegistry(List.of(
                new LatestNewsTool(newsStore, renderer),
                new SearchNewsTool(newsStore, renderer),
                new GetNewsTool(newsStore, renderer),
                new NewsStatsTool(newsStore)), new ObjectMapper());
    }

    /** 带上语义检索工具的注册表：提示词第 7/8 条应该随它出现。 */
    private ToolRegistry registryWithRag() {
        NewsToolRenderer renderer = new NewsToolRenderer(TestClock.cst(), TestViews.factory());
        return new ToolRegistry(List.of(
                new LatestNewsTool(newsStore, renderer),
                new SearchNewsTool(newsStore, renderer),
                new GetNewsTool(newsStore, renderer),
                new NewsStatsTool(newsStore),
                new RelatedNewsTool(newsStore, mock(RagSearchService.class), renderer)),
                new ObjectMapper());
    }

    private PromptComposer composer(ToolRegistry tools) {
        return new PromptComposer(tools);
    }

    private long seed(String title) {
        return TestDb.insert(jdbc, "item-" + System.nanoTime(), title,
                "正文内容", System.currentTimeMillis() / 1000);
    }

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

    @Test
    @DisplayName("连续无进展则中止")
    void stallsAreCapped() {
        llm.script(List.of(
                new ResearchLlm.Turn("", List.of(), 10, 1, 10),
                new ResearchLlm.Turn("", List.of(), 10, 1, 10)
        ));

        assertThrows(ApiException.class,
                () -> service.ask("测试", null, "tester", null, Proc.NOOP));
        // 两次空转 + 一次兜底逼问，绝不会跑到 MAX_TOOL_ROUNDS 之后还在循环
        assertThat(llm.callCount()).isLessThanOrEqualTo(3);
    }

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

        assertEquals(Rounds.MAX_TOOL_ROUNDS, r.rounds());
        assertThat(r.answer().text()).contains("最终结论");
        // 关键断言：收束那一轮 tools 必须是 null，否则模型会继续要工具
        assertThat(llm.lastTools()).isNull();
    }

    @Test
    @DisplayName("渠道不支持 tools 时直接拒，不跑循环")
    void rejectsWhenProviderHasNoTools() {
        props.getAgent().setSupportsTools(false);
        AgentResearchService noTools = new AgentResearchService(
                new AgentRunStore(jdbc), llm, registry(), composer(registry()),
                props, new ObjectMapper(), new AgentGate(props), TestClock.cst(), metrics());

        ApiException e = assertThrows(ApiException.class,
                () -> noTools.ask("测试", null, "tester", null, Proc.NOOP));
        assertEquals(503, e.status());
        assertEquals("PROVIDER_NO_TOOLS", e.code());
        // 关键：没进循环、没落库、没调模型
        assertEquals(0, llm.callCount());
        // 开流前的门也要拦住（SSE 一开流就 200 了，之后只能塞事件里）
        assertThrows(ApiException.class, () -> noTools.preflight("tester", null));
    }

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

    @Test
    @DisplayName("空问题 400")
    void emptyQuestionRejected() {
        assertThrows(ApiException.class, () -> service.ask("  ", null, "tester", null, Proc.NOOP));
        assertThat(llm.callCount()).isZero();
    }

    // ---------------------------------------------------------------- Step 3 会话记忆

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
        assertThrows(ApiException.class,
                () -> service.ask("注定失败的问题", "t1", "tester", null, Proc.NOOP));

        // 同一会话再问：记忆里不该出现那个失败的问题
        llm.script(List.of(answer("答二 [[%d]]。".formatted(id))));
        service.ask("第二问", "t1", "tester", null, Proc.NOOP);
        assertThat(llm.lastSystem()).doesNotContain("注定失败的问题");
    }

    @Test
    @DisplayName("提示词里的工具清单跟着注册表走：没有语义检索工具就不介绍它")
    void systemPromptFollowsRegisteredTools() {
        // 只有 4 个基础工具：工具名进「你可以用工具（…）」那一行，且不该提 find_related_news
        llm.script(List.of(answer("答一。")));
        service.ask("第一问", null, "tester", null, Proc.NOOP);
        assertThat(llm.lastSystem())
                .contains("latest_news / search_news / get_news / news_stats")
                .doesNotContain("find_related_news");

        // 换成带语义检索的注册表（等价于 app.rag.search-enabled=true）
        ToolRegistry withRag = registryWithRag();
        AgentResearchService ragService = new AgentResearchService(
                new AgentRunStore(jdbc), llm, withRag, composer(withRag),
                props, new ObjectMapper(), new AgentGate(props), TestClock.cst(), metrics());
        llm.script(List.of(answer("答二。")));
        ragService.ask("第二问", null, "tester", null, Proc.NOOP);
        // 提示词介绍了工具却没在 schema 里给出，或者反过来，都会让模型瞎试
        assertThat(llm.lastSystem()).contains("find_related_news").contains("只是语义相近");
    }

    @Test
    @DisplayName("问答终态计数：成功记 ok，空回答记 fail，被额度/BUSY 挡下的不记")
    void countsRunOutcomes() {
        MeterRegistry reg = new SimpleMeterRegistry();
        AgentResearchService svc = new AgentResearchService(new AgentRunStore(jdbc), llm,
                registry(), composer(registry()), props, new ObjectMapper(), new AgentGate(props),
                TestClock.cst(), new AiMetrics(reg));

        llm.script(List.of(answer("降准落地，银行间流动性转松。")));
        svc.ask("问一", null, "tester", null, Proc.NOOP);
        assertThat(reg.counter(AiMetrics.AGENT_RUN, "result", "ok").count())
                .as("成功只记一次，不是「几轮模型调用就记几次」")
                .isEqualTo(1.0);

        // 连「不带工具的强制作答」也是空的 → 502 EMPTY_ANSWER
        llm.script(List.of(answer("")));
        assertThrows(ApiException.class, () -> svc.ask("问二", null, "tester", null, Proc.NOOP));
        assertThat(reg.counter(AiMetrics.AGENT_RUN, "result", "fail").count())
                .as("失败也要记：失败路径同样烧了最多 4 轮 token")
                .isEqualTo(1.0);
    }

    // ---------------------------------------------------------------- 假模型
    static ResearchLlm.Turn tools(String name, String args) {
        return new ResearchLlm.Turn("", List.of(new ResearchLlm.ToolCall("c1", name, args)), 10, 1, 10);
    }

    static ResearchLlm.Turn answer(String text) {
        return new ResearchLlm.Turn(text, List.of(), 10, 5, 10);
    }

    @Test
    @DisplayName("尝试额度：失败也计数，到顶就不再放行")
    void attemptCapCountsFailures() {
        long now = System.currentTimeMillis() / 1000;
        AgentRunStore store = new AgentRunStore(jdbc);
        store.insertResearchRunning("r_f1", "上一次失败的提问", "tester", "t_f", null);
        store.markFailed("r_f1", "boom", 100, 0, 10);
        jdbc.update("UPDATE agent_run SET created_at = ? WHERE id = ?", now, "r_f1");

        props.getAgent().setDailyAttemptCap(1);

        ApiException e = assertThrows(ApiException.class,
                () -> service.ask("再问一次", null, "tester", null, Proc.NOOP));
        assertEquals(429, e.status());
        assertEquals("CAPPED", e.code());
        // 关键：压根没调模型。只数 succeeded 时这里会照常放行，白烧 4 轮
        assertEquals(0, llm.callCount());
    }

    @Test
    @DisplayName("并发到顶立刻 429 BUSY，不排队等超时")
    void concurrentLimitRejectsImmediately() {
        AppProps one = new AppProps();
        one.getAgent().setEnabled(true);
        one.getAgent().setMaxConcurrent(1);
        AgentGate gate = new AgentGate(one);
        AgentResearchService gated = new AgentResearchService(
                new AgentRunStore(jdbc), llm, registry(), composer(registry()),
                one, new ObjectMapper(), gate, TestClock.cst(), metrics());

        assertThat(gate.tryEnter()).isTrue();
        ApiException e = assertThrows(ApiException.class,
                () -> gated.ask("并发问题", null, "tester", null, Proc.NOOP));
        assertEquals(429, e.status());
        assertEquals("BUSY", e.code());

        gate.leave();
        // 还回去之后同一个服务能正常进（只是这里没脚本，模型会返回空 → 走失败路径）
        assertThat(gate.tryEnter()).isTrue();
        gate.leave();
    }

    static final class FakeResearchLlm implements ResearchLlm {
        private final List<Turn> script = new ArrayList<>();
        private int calls = 0;
        private JsonNode lastTools;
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
