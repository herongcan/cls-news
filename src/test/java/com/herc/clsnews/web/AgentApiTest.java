package com.herc.clsnews.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.agent.AgentGate;
import com.herc.clsnews.agent.AgentResearchService;
import com.herc.clsnews.agent.AgentRunStore;
import com.herc.clsnews.agent.PromptComposer;
import com.herc.clsnews.agent.ProviderProbe;
import com.herc.clsnews.agent.ProviderProber;
import com.herc.clsnews.agent.ResearchLlm;
import com.herc.clsnews.agent.ToolRegistry;
import com.herc.clsnews.agent.tool.GetNewsTool;
import com.herc.clsnews.agent.tool.LatestNewsTool;
import com.herc.clsnews.agent.tool.NewsStatsTool;
import com.herc.clsnews.agent.tool.NewsToolRenderer;
import com.herc.clsnews.agent.tool.SearchNewsTool;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.metrics.AiMetrics;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestViews;

class AgentApiTest {

    @TempDir
    Path tmp;

    private JdbcTemplate jdbc;
    private AgentRunStore runs;
    private MockMvc mvc;
    private AppProps props;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(tmp);
        props = new AppProps();
        props.getAgent().setEnabled(true);
        props.getAgent().setDailyCap(100);
        runs = new AgentRunStore(jdbc);
        // 探针要发真 HTTP，这里只关心 HTTP 层，打桩即可
        ProviderProber prober = mock(ProviderProber.class);
        when(prober.lastProbe()).thenReturn(ProviderProbe.never());
        mvc = MockMvcBuilders
                .standaloneSetup(new AgentController(props, new AgentStreams(),
                        researchService(), runs, new AgentGate(props), TestClock.cst(), prober))
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    private AgentResearchService researchService() {
        NewsToolRenderer renderer = new NewsToolRenderer(TestClock.cst(), TestViews.factory());
        NewsStore store = new NewsStore(jdbc);
        ToolRegistry tools = new ToolRegistry(List.of(
                new LatestNewsTool(store, renderer),
                new SearchNewsTool(store, renderer),
                new GetNewsTool(store, renderer),
                new NewsStatsTool(store)), mapper);
        return new AgentResearchService(runs, new FakeResearchLlm(), tools,
                new PromptComposer(tools), props, mapper, new AgentGate(props), TestClock.cst(),
                new AiMetrics(new SimpleMeterRegistry()));
    }

    private record Resp(int status, JsonNode body) {
    }

    private Resp getJson(String path, String... params) throws Exception {
        MockHttpServletRequestBuilder b = get(path);
        for (int i = 0; i + 1 < params.length; i += 2) {
            b = b.param(params[i], params[i + 1]);
        }
        return read(b);
    }

    private Resp read(MockHttpServletRequestBuilder b) throws Exception {
        MvcResult r = mvc.perform(b).andReturn();
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return new Resp(r.getResponse().getStatus(),
                body.isBlank() ? mapper.createObjectNode() : mapper.readTree(body));
    }

    private void seedTurn(String runId, String threadId, String question, long at, boolean ok) {
        runs.insertResearchRunning(runId, question, "anonymous", threadId, null);
        if (ok) {
            runs.markResearchSucceeded(runId,
                    "{\"text\":\"回答 " + runId + " [[1]]\",\"refs\":[1]}", 100, 20, "fake-model", 900);
        } else {
            runs.markFailed(runId, "boom", 100, 0, 900);
        }
        jdbc.update("UPDATE agent_run SET created_at = ? WHERE id = ?", at, runId);
    }

    @Test
    @DisplayName("历史列表：按最近提问排序，标题取首问而不是最近一问")
    void threadsListSessions() throws Exception {
        seedTurn("r_a1", "t_a", "英伟达最近怎么了", 1000, true);
        seedTurn("r_a2", "t_a", "那第二条呢", 1200, true);
        seedTurn("r_b1", "t_b", "半导体板块怎么样", 2000, true);

        Resp r = getJson("/api/agent/threads");

        assertThat(r.status()).isEqualTo(200);
        JsonNode items = r.body().get("items");
        assertThat(items).hasSize(2);
        // 最近在前：t_b 的最后一问比 t_a 晚
        assertThat(items.get(0).get("threadId").asText()).isEqualTo("t_b");
        assertThat(items.get(0).get("turns").asInt()).isEqualTo(1);
        JsonNode a = items.get(1);
        assertThat(a.get("threadId").asText()).isEqualTo("t_a");
        assertThat(a.get("turns").asInt()).isEqualTo(2);
        // 关键：标题是「英伟达最近怎么了」，不是最近那轮「那第二条呢」
        assertThat(a.get("first").asText()).isEqualTo("英伟达最近怎么了");
        assertThat(a.get("startedAt").asLong()).isEqualTo(1000);
        assertThat(a.get("lastAt").asLong()).isEqualTo(1200);
    }

    @Test
    @DisplayName("历史详情：还原成 user/ai 交替的消息，引用与时间都在")
    void threadDetailReplays() throws Exception {
        seedTurn("r_a1", "t_a", "英伟达最近怎么了", 1000, true);
        seedTurn("r_a2", "t_a", "那第二条呢", 1200, true);

        Resp r = getJson("/api/agent/threads/t_a");

        assertThat(r.status()).isEqualTo(200);
        JsonNode msgs = r.body().get("messages");
        assertThat(msgs).hasSize(4);
        assertThat(msgs.get(0).get("role").asText()).isEqualTo("user");
        assertThat(msgs.get(0).get("text").asText()).isEqualTo("英伟达最近怎么了");
        assertThat(msgs.get(1).get("role").asText()).isEqualTo("ai");
        assertThat(msgs.get(1).get("text").asText()).contains("r_a1");
        assertThat(msgs.get(1).get("refs").get(0).asLong()).isEqualTo(1);
        assertThat(msgs.get(2).get("text").asText()).isEqualTo("那第二条呢");
        assertThat(msgs.get(3).get("at").asLong()).isEqualTo(1200);
    }

    @Test
    @DisplayName("没答成的会话不进历史：点进去会是一页空白，不如不列")
    void failedTurnsAreHidden() throws Exception {
        seedTurn("r_c1", "t_c", "一个当时没答上的问题", 3000, false);

        Resp list = getJson("/api/agent/threads");
        assertThat(list.body().get("items")).isEmpty();

        Resp one = getJson("/api/agent/threads/t_c");
        assertThat(one.status()).isEqualTo(404);
        assertThat(one.body().get("code").asText()).isEqualTo("NO_THREAD");
    }

    @Test
    @DisplayName("历史列表按账号隔离：别人的提问标题不该出现在我的列表里")
    void threadsAreScopedToActor() throws Exception {
        runs.insertResearchRunning("r_x1", "别人的问题", "someone-else", "t_x", null);
        runs.markResearchSucceeded("r_x1", "{\"text\":\"x\",\"refs\":[]}", 10, 5, "fake-model", 100);

        Resp r = getJson("/api/agent/threads");

        assertThat(r.body().get("items")).isEmpty();
    }

    @Test
    @DisplayName("历史详情按账号隔离：别人的会话一律按不存在处理")
    void threadDetailIsScopedToActor() throws Exception {
        // 列表隔离了、详情没隔离，是最常见的越权形态：thread_id 可枚举，猜到就能读全文
        runs.insertResearchRunning("r_y1", "别人的问题", "someone-else", "t_y", null);
        runs.markResearchSucceeded("r_y1", "{\"text\":\"秘密内容\",\"refs\":[]}", 10, 5, "fake-model", 100);

        Resp r = getJson("/api/agent/threads/t_y");

        assertThat(r.status()).isEqualTo(404);
        assertThat(r.body().get("code").asText()).isEqualTo("NO_THREAD");
        assertThat(r.body().toString()).doesNotContain("秘密内容");
    }

    @Test
    @DisplayName("用量：尝试数含失败，tokens 与成功侧延迟分开统计")
    void usageCountsAttemptsIncludingFailures() throws Exception {
        long now = System.currentTimeMillis() / 1000;
        seedTurn("r_u1", "t_u", "成功的一次", now, true);
        seedTurn("r_u2", "t_u", "失败的一次", now, false);

        Resp r = getJson("/api/agent/usage");

        assertThat(r.status()).isEqualTo(200);
        JsonNode today = r.body().get("today");
        assertThat(today.get("attempts").asLong()).isEqualTo(2);
        assertThat(today.get("succeeded").asLong()).isEqualTo(1);
        assertThat(today.get("failed").asLong()).isEqualTo(1);
        // 失败那次的 100 输入 token 也要算进来，否则报表少掉最贵的一块
        assertThat(today.get("tokensIn").asLong()).isEqualTo(200);
        assertThat(today.get("avgLatencyMs").asLong()).isEqualTo(900);
        assertThat(r.body().get("caps").get("remaining").asInt()).isEqualTo(99);
        assertThat(r.body().get("concurrency").get("limit").asInt()).isEqualTo(4);
        assertThat(r.body().get("recentFailures")).hasSize(1);
        assertThat(r.body().get("recentFailures").get(0).get("error").asText()).isEqualTo("boom");
    }

    @Test
    @DisplayName("用量只对可写账号开放")
    void usageIsRwOnly() throws Exception {
        Resp r = read(get("/api/agent/usage").requestAttr(BasicAuthFilter.ROLE_ATTR, "ro"));

        assertThat(r.status()).isEqualTo(403);
        assertThat(r.body().get("code").asText()).isEqualTo("FORBIDDEN");
    }

    static final class FakeResearchLlm implements ResearchLlm {

        @Override
        public Turn chat(List<Message> messages, JsonNode tools) {
            return new Turn("", List.of(), 0, 0, 1);
        }

        @Override
        public boolean ready() {
            return true;
        }

        @Override
        public String modelName() {
            return "fake-model";
        }
    }
}
