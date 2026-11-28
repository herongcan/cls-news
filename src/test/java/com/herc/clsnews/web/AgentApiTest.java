package com.herc.clsnews.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.agent.AgentResearchService;
import com.herc.clsnews.agent.AgentRunStore;
import com.herc.clsnews.agent.ResearchLlm;
import com.herc.clsnews.agent.ToolRegistry;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 历史会话两个只读接口的契约测试，全部假模型、0 token。
 *
 * <p>要钉死的是三个承诺：
 * <ol>
 *   <li>列表按最近提问排序，<b>标题取首问</b> —— 拿最近一问当标题，一片「那第二条呢」
 *       谁也认不出是哪段对话</li>
 *   <li>详情还原成 user/ai 交替的消息，引用和时间都在</li>
 *   <li>失败的轮次不进历史，也不把别人的会话列给我</li>
 * </ol>
 */
class AgentApiTest {

    @TempDir
    Path tmp;

    private JdbcTemplate jdbc;
    /** 与控制器共用同一个 store：用例要从接口写、从库里读，各 new 一个也能通，但会掩盖"两个 bean 各持一份连接"这类问题 */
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
        mvc = MockMvcBuilders
                .standaloneSetup(new AgentController(props, new AgentStreams(),
                        researchService(), runs))
                .build();
    }

    /** 本测试只关心历史接口，research 用一份「能构造」的假实现即可。 */
    private AgentResearchService researchService() {
        return new AgentResearchService(runs, new FakeResearchLlm(),
                new ToolRegistry(new NewsStore(jdbc), mapper), props, mapper);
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

    /**
     * 种一轮 research。
     *
     * <p><b>时间显式写死，不用 now()</b>：{@code insertResearchRunning} 用的是秒级
     * {@code now()}，同一秒内种的多行 created_at 完全相同，「最近的在前」就验证不了 ——
     * 用例会退化成一条「只要不抛异常就绿」的假测试。
     *
     * <p><b>actor 用 anonymous</b>：standalone MockMvc 没装 BasicAuthFilter，
     * {@link Roles#of} 判为 rw，{@code actorOf} 于是回落到 anonymous。种子不跟这条
     * 走的话列表恒为空，失败看起来像 SQL 写错了。
     */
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

    /** research 的假模型。本测试不跑 research，只要有这个 Bean 能构造 AgentController 即可。 */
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
