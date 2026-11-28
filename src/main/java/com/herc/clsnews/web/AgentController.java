package com.herc.clsnews.web;

import com.herc.clsnews.agent.AgentException;
import com.herc.clsnews.agent.AgentResearchService;
import com.herc.clsnews.agent.AgentRunStore;
import com.herc.clsnews.agent.Proc;
import com.herc.clsnews.agent.ProviderCaps;
import com.herc.clsnews.agent.Step;
import com.herc.clsnews.config.AppProps;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Agent 能力的三组接口：自由问答、历史会话、供应商能力。
 *
 * <p>模板主线（templates / precheck / ask / runs / health）已于 2026-11-29 下线：
 * 同一批新闻用自由问答能得到更好的结论，两个入口并存只会让人分不清该点哪个。
 *
 * <p>读写分工：{@code threads} / {@code provider} 都是免费且无副作用的查询，
 * 只有 {@code research} 会真的调模型。这个划分决定了「打开聊天窗口不花钱」能不能成立。
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    private final AppProps props;
    private final AgentStreams streams;
    private final AgentResearchService research;
    private final AgentRunStore runs;

    public AgentController(AppProps props, AgentStreams streams, AgentResearchService research,
                           AgentRunStore runs) {
        this.props = props;
        this.streams = streams;
        this.research = research;
        this.runs = runs;
    }

    // ---------------------------------------------------------------- research

    /**
     * 自由提问：同步版。模型自己决定查什么、查几次，返回一段带 [[id]] 引用的回答。
     *
     * <p>响应体是 {@code {runId, status, text, refs, rounds, meta}}。
     * 流式版见 {@link #researchStream}；两条路共用 {@link AgentResearchService#ask}，
     * 判定与记账不会分叉。
     */
    @PostMapping("/research")
    public ResponseEntity<?> research(@RequestBody(required = false) ResearchBody body,
                                      HttpServletRequest req) {
        String role = Roles.of(req);
        String question = body == null ? null : body.question();
        String threadId = body == null ? null : body.threadId();
        try {
            AgentResearchService.Result r = research.ask(question, threadId, actorOf(req, role),
                    Roles.capOf(role, props), Proc.NOOP);
            return ResponseEntity.ok(viewResearch(r));
        } catch (AgentException e) {
            return error(e);
        }
    }

    /**
     * 自由提问：流式版。过程（每一轮工具调用）和正文增量一行一行推回来。
     *
     * <p>事件只有五种：
     * <ul>
     *   <li>{@code open} —— 流已建立，开始查库</li>
     *   <li>{@code step} —— 走完一步（分析第 N 轮 / 检索 search_news / 引用校验），data 是一个 {@code Step}</li>
     *   <li>{@code delta} —— 正文增量，data 是 {@code {"t": "..."}}，前端按 30–50ms 合并渲染</li>
     *   <li>{@code done} —— 终态，data 与 {@link #research} 的响应体完全同构</li>
     *   <li>{@code error} —— 没能开始或中途炸了。{@code code} 与同步接口一致</li>
     * </ul>
     *
     * <p><b>开流前的三道门走同步返回</b>：没开、没 key、没额度，这三种情况必须还是
     * 4xx / 5xx，不能变成「200 + 一个 error 事件」—— 否则前端和监控看到的永远是 200，
     * 分不清「接口坏了」和「今天用完了」。
     */
    @PostMapping("/research/stream")
    public Object researchStream(@RequestBody(required = false) ResearchBody body,
                                 HttpServletRequest req) {
        String role = Roles.of(req);
        String question = body == null ? null : body.question();
        String threadId = body == null ? null : body.threadId();
        String actor = actorOf(req, role);
        Integer cap = Roles.capOf(role, props);

        try {
            if (!research.llmReady()) {
                return error(new AgentException(503, "NOT_READY", "模型未就绪，检查 API key 是否配置"));
            }
            research.preflight(actor, cap);
        } catch (AgentException e) {
            return error(e);
        }

        // 多轮工具调用意味着多次模型往返，时间上限要比单次调用宽
        SseEmitter emitter = new SseEmitter(props.getAgent().getTimeoutMs() * 4 + 20_000L);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onTimeout(() -> { closed.set(true); emitter.complete(); });
        emitter.onError(t -> closed.set(true));
        emitter.onCompletion(() -> closed.set(true));

        ScheduledFuture<?> beat = streams.ping(
                () -> push(emitter, closed, SseEmitter.event().comment("ping")));

        streams.submit(() -> {
            try {
                push(emitter, closed, SseEmitter.event().name("open")
                        .data(Map.of("at", System.currentTimeMillis()), MediaType.APPLICATION_JSON));
                Proc.Sink sink = new Proc.Sink() {
                    @Override
                    public void step(Step s) {
                        push(emitter, closed, SseEmitter.event().name("step")
                                .data(s, MediaType.APPLICATION_JSON));
                    }

                    /**
                     * 正文增量。一帧一小段（几个字），前端按 40ms 合并渲染。
                     *
                     * <p>为什么不像过程那样打包成 step 推：step 的语义是「完成了一步」，
                     * 一次生成就那么几步；正文是几百帧的增量，塞进 step 会让前端的
                     * 「按 k 覆盖 / 折叠摘要」全部失去意义。
                     */
                    @Override
                    public void delta(String chunk) {
                        push(emitter, closed, SseEmitter.event().name("delta")
                                .data(chunkPayload(chunk), MediaType.APPLICATION_JSON));
                    }
                };
                AgentResearchService.Result r = research.ask(question, threadId, actor, cap, sink);
                push(emitter, closed, SseEmitter.event().name("done")
                        .data(viewResearch(r), MediaType.APPLICATION_JSON));
            } catch (AgentException e) {
                log.info("自由提问流式中止 code={}：{}", e.code(), e.getMessage());
                push(emitter, closed, SseEmitter.event().name("error").data(
                        Map.of("code", e.code(), "error", String.valueOf(e.getMessage())),
                        MediaType.APPLICATION_JSON));
            } catch (Exception e) {
                log.error("自由提问流式异常", e);
                push(emitter, closed, SseEmitter.event().name("error").data(
                        Map.of("code", "INTERNAL", "error", String.valueOf(e.getMessage())),
                        MediaType.APPLICATION_JSON));
            } finally {
                beat.cancel(false);
                closed.set(true);
                try { emitter.complete(); } catch (Exception ignored) { }
            }
        });
        return emitter;
    }

    /**
     * 正文增量的载荷。
     *
     * <p><b>必须包成对象，不能直接 {@code .data(chunk, APPLICATION_JSON)}</b>：
     * SseEmitter 遇到 String 走的是 StringHttpMessageConverter，写出去是<b>裸文本</b>，
     * 不是带引号的 JSON。前端统一 {@code JSON.parse} 的后果是：
     * <ul>
     *   <li>中文帧（{@code data: 你想}）解析失败 → 被当成坏帧丢掉；</li>
     *   <li>恰好是纯数字的帧（{@code data: 127}）解析成功，变成 number 存活下来。</li>
     * </ul>
     * 于是界面上只剩一串数字，中文要等 {@code done}（那个是真 JSON）才整段出现。
     * 包成 {@code {"t": "..."}} 之后 Jackson 一定会做 JSON 转义，内容里的换行和引号
     * 也不会再撑破 SSE 的帧边界（裸文本里出现换行会把一帧切成两帧）。
     */
    private static Map<String, Object> chunkPayload(String chunk) {
        return Map.of("t", chunk == null ? "" : chunk);
    }

    /**
     * 往流里写一次。失败只标记断开，<b>不往外抛</b>。
     *
     * <p>这一点比看起来重要：客户端关掉页面时 send 会抛 IO 异常，而这一刻模型正在跑。
     * 让这个异常冒出去，这次生成会连着失败 —— 钱花了、结论没了、下次还得再花一次。
     * 断线是传输层的事，业务该照常跑完并落库。
     */
    private static void push(SseEmitter emitter, AtomicBoolean closed, SseEmitter.SseEventBuilder ev) {
        if (closed.get()) {
            return;
        }
        try {
            emitter.send(ev);
        } catch (Exception e) {
            closed.set(true);
            try {
                emitter.complete();
            } catch (Exception ignored) {
                // 同上
            }
        }
    }

    /** research 的响应体。 */
    private static Map<String, Object> viewResearch(AgentResearchService.Result r) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("rounds", r.rounds());
        meta.put("tokensIn", r.tokensIn());
        meta.put("tokensOut", r.tokensOut());
        meta.put("generatedAt", r.generatedAt());
        meta.put("model", r.model());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", r.runId());
        body.put("threadId", r.threadId());
        body.put("status", r.status());
        body.put("text", r.answer() == null ? "" : r.answer().text());
        body.put("refs", r.answer() == null ? List.of() : r.answer().refs());
        body.put("steps", r.steps() == null ? List.of() : r.steps());
        body.put("meta", meta);
        return body;
    }

    /**
     * research 的请求体。
     *
     * @param question 问题
     * @param threadId 会话 id。第一次提问留空，后端签发一个新的并在响应里返回；
     *                 之后每次追问都带上它，才有「那第二条呢」这种指代
     */
    public record ResearchBody(String question, String threadId) {
    }

    // ---------------------------------------------------------------- 历史会话

    /**
     * 历史会话列表。<b>纯读、0 token</b>，可以反复刷。
     *
     * <p>它解决的是「浮层一关，刚才聊的全没了」：会话正文只活在前端组件里
     * （{@code messages} 是内存 ref），而库里每一轮都有 {@code answer_json} 和引用。
     * 这个接口只是把已经付过钱的数据重新读出来，不产生任何模型调用。
     *
     * <p><b>为什么按账号过滤</b>：{@code trigger_by} 是每一轮都记了的，
     * 多账号下把别人的提问标题列出来属于越界 —— 列表是主动推送，没有 runId 当门槛。
     *
     * <p>分页先不做：单机数据量是「一人一天几问」，按 limit 取最近 20 条已经覆盖
     * 真实使用。真到了需要翻页的规模，游标会加在 {@code last_at} 上，而不是 OFFSET。
     */
    @GetMapping("/threads")
    public Map<String, Object> threads(
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            HttpServletRequest req) {
        int n = Math.max(1, Math.min(limit, 50));
        List<Map<String, Object>> items = new ArrayList<>();
        for (AgentRunStore.ThreadRow t : runs.recentThreads(actorOf(req, Roles.of(req)), n)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("threadId", t.threadId());
            m.put("first", t.firstQuestion());
            m.put("turns", t.turns());
            m.put("startedAt", t.startedAt());
            m.put("lastAt", t.lastAt());
            items.add(m);
        }
        return Map.of("items", items);
    }

    /**
     * 一个会话的全部轮次，按时间正序，直接能还原成聊天界面。
     *
     * <p><b>返回扁平的 role/text/refs 数组，而不是带 steps 的完整快照</b>：
     * 过程（检索了几次、查了什么）对「回看结论」没有价值，而它体积是正文的三倍。
     * 前端把历史消息渲染成 {@code folded: true} 的气泡，过程那一行自然就不出现。
     *
     * <p>不做角色校验：threadId 是不可猜测的随机串，能拿到它就说明这轮对话
     * 本来就在使用者手上；再挡一次只会让「换设备回看」多一个坑。
     */
    @GetMapping("/threads/{id}")
    public ResponseEntity<?> thread(@PathVariable String id) {
        List<AgentRunStore.TalkRow> rows = runs.threadTurns(id);
        if (rows.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of(
                    "error", "这个会话没有可回看的回答：" + id, "code", "NO_THREAD"));
        }
        List<Map<String, Object>> msgs = new ArrayList<>(rows.size() * 2);
        for (AgentRunStore.TalkRow r : rows) {
            Map<String, Object> ask = new LinkedHashMap<>();
            ask.put("role", "user");
            ask.put("text", r.question());
            ask.put("at", r.at());
            msgs.add(ask);

            Map<String, Object> ai = new LinkedHashMap<>();
            ai.put("role", "ai");
            ai.put("text", r.text());
            ai.put("refs", r.refs());
            ai.put("at", r.at());
            msgs.add(ai);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("threadId", id);
        body.put("messages", msgs);
        return ResponseEntity.ok(body);
    }

    // ---------------------------------------------------------------- 供应商能力

    /**
     * 供应商能力 + 上次探针结果。<b>只读、0 token</b>，可以按秒打。
     *
     * <p>{@code researchReady} 是给界面用的单一判据：开关没关、key 有、渠道声明支持 tools，
     * 三条同时满足才为 true。前端据此决定「问」按钮是否置灰，不用自己拼三个字段。
     */
    @GetMapping("/provider")
    public Map<String, Object> provider() {
        ProviderCaps caps = research.caps();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("provider", caps.provider());
        body.put("model", research.modelName());
        body.put("researchReady", props.getAgent().isEnabled() && research.llmReady() && caps.canResearch());
        body.put("caps", caps);
        body.put("probe", research.lastProbe());
        return body;
    }

    /**
     * 真调一次模型，核对 function calling 到底能不能用。<b>花约 1 分钱。</b>
     *
     * <p>是个 POST 而不是 GET，且限可写角色：它会产生真实费用和真实用量，
     * 不能让人（或爬虫）刷新页面就触发。结果同时缓存进 {@code lastProbe}，
     * 之后 GET {@code /provider} 就能反复看，不必重复花钱。
     */
    @PostMapping("/provider/probe")
    public ResponseEntity<?> providerProbe(HttpServletRequest req) {
        if (!BasicAuthFilter.ROLE_RW.equals(Roles.of(req))) {
            return error(new AgentException(403, "FORBIDDEN", "只有可写账号能触发探针（会花一次模型调用）"));
        }
        return ResponseEntity.ok(research.probeTools());
    }

    /**
     * 记账用的 actor。游客记自己的名字，其余记账号名；没开鉴权时记 {@code anonymous}。
     *
     * <p>必须和 {@link Roles#quotaActor} 的取法能对上：那边返回 null 表示"看全站"，
     * 这边如果也返回 null，{@code agent_run.actor} 就会一片空白，事后查"这 1 万 token 是谁花的"
     * 会完全没有线索。
     */
    private static String actorOf(HttpServletRequest req, String role) {
        Object u = req.getAttribute(BasicAuthFilter.USER_ATTR);
        if (u != null && !String.valueOf(u).isBlank()) {
            return String.valueOf(u);
        }
        return BasicAuthFilter.ROLE_RW.equals(role) ? "anonymous" : role;
    }

    private static ResponseEntity<?> error(AgentException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getMessage());
        // 前端据此区分"等几秒再来"（BUSY）、"去改配置"（NOT_READY）、"今天别点了"（CAPPED）
        body.put("code", e.code());
        return ResponseEntity.status(e.status()).body(body);
    }
}
