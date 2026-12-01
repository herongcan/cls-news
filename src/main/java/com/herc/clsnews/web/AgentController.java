package com.herc.clsnews.web;

import com.herc.clsnews.agent.AgentException;
import com.herc.clsnews.agent.AgentGate;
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

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    private final AppProps props;
    private final AgentStreams streams;
    private final AgentResearchService research;
    private final AgentRunStore runs;
    private final AgentGate gate;

    public AgentController(AppProps props, AgentStreams streams, AgentResearchService research,
                           AgentRunStore runs, AgentGate gate) {
        this.props = props;
        this.streams = streams;
        this.research = research;
        this.runs = runs;
        this.gate = gate;
    }

    // ---------------------------------------------------------------- research

    @PostMapping("/research")
    public ResponseEntity<?> research(@RequestBody(required = false) ResearchBody body,
                                      HttpServletRequest req) {
        String role = Roles.of(req);
        String question = body == null ? null : body.question();
        String threadId = body == null ? null : body.threadId();
        try {
            AgentResearchService.Result r = research.ask(question, threadId, actorOf(req, role),
                    Roles.agentCapOf(role, props), Proc.NOOP);
            return ResponseEntity.ok(viewResearch(r));
        } catch (AgentException e) {
            return error(e);
        }
    }

    @PostMapping("/research/stream")
    public Object researchStream(@RequestBody(required = false) ResearchBody body,
                                 HttpServletRequest req) {
        String role = Roles.of(req);
        String question = body == null ? null : body.question();
        String threadId = body == null ? null : body.threadId();
        String actor = actorOf(req, role);
        Integer cap = Roles.agentCapOf(role, props);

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

        Runnable task = () -> {
            try {
                push(emitter, closed, SseEmitter.event().name("open")
                        .data(Map.of("at", System.currentTimeMillis()), MediaType.APPLICATION_JSON));
                Proc.Sink sink = new Proc.Sink() {
                    @Override
                    public void step(Step s) {
                        push(emitter, closed, SseEmitter.event().name("step")
                                .data(s, MediaType.APPLICATION_JSON));
                    }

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
        };
        try {
            streams.submit(task);
        } catch (RejectedExecutionException e) {
            // 队列满就当场拒绝：让用户等一个注定超时的 SSE，比直接说「稍后再试」更糟
            beat.cancel(false);
            closed.set(true);
            try { emitter.complete(); } catch (Exception ignored) { }
            log.warn("问答线程池已满，拒绝一个请求");
            return error(new AgentException(429, "BUSY", "同时在线的提问太多，稍后再试"));
        }
        return emitter;
    }

    private static Map<String, Object> chunkPayload(String chunk) {
        return Map.of("t", chunk == null ? "" : chunk);
    }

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

    public record ResearchBody(String question, String threadId) {
    }

    // ---------------------------------------------------------------- 历史会话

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

    @GetMapping("/threads/{id}")
    public ResponseEntity<?> thread(@PathVariable String id, HttpServletRequest req) {
        // 归属校验在 SQL 里做：查不到就按不存在处理，不用「存在但不属于你」这种
        // 区别对待 —— 那等于告诉对方这个 id 是真的
        List<AgentRunStore.TalkRow> rows = runs.threadTurns(id, actorOf(req, Roles.of(req)));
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

    @GetMapping("/provider")
    public Map<String, Object> provider() {
        ProviderCaps caps = research.caps();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("provider", caps.provider());
        body.put("model", research.modelName());
        body.put("modelClient", research.clientName());
        body.put("researchReady", props.getAgent().isEnabled() && research.llmReady() && caps.canResearch());
        body.put("caps", caps);
        body.put("probe", research.lastProbe());
        return body;
    }

    @PostMapping("/provider/probe")
    public ResponseEntity<?> providerProbe(HttpServletRequest req) {
        if (!BasicAuthFilter.ROLE_RW.equals(Roles.of(req))) {
            return error(new AgentException(403, "FORBIDDEN", "只有可写账号能触发探针（会花一次模型调用）"));
        }
        return ResponseEntity.ok(research.probeTools());
    }

    // 用量看板：额度是软的（检查与执行之间有窗口），真正要知道的是「今天花了多少」
    @GetMapping("/usage")
    public ResponseEntity<?> usage(HttpServletRequest req) {
        if (!BasicAuthFilter.ROLE_RW.equals(Roles.of(req))) {
            return error(new AgentException(403, "FORBIDDEN", "只有可写账号能看用量"));
        }
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        LocalDate today = LocalDate.now(zone);
        long dayStart = today.atStartOfDay(zone).toEpochSecond();

        long attempts = 0;
        long ok = 0;
        long failed = 0;
        long running = 0;
        long tokensIn = 0;
        long tokensOut = 0;
        long okLatency = 0;
        for (AgentRunStore.UsageRow row : runs.usageSince(dayStart)) {
            attempts += row.count();
            tokensIn += row.tokensIn();
            tokensOut += row.tokensOut();
            switch (row.status()) {
                case "succeeded" -> {
                    ok = row.count();
                    okLatency = row.avgLatencyMs();
                }
                case "failed" -> failed = row.count();
                case "running" -> running = row.count();
                default -> { }
            }
        }

        AppProps.Agent cfg = props.getAgent();
        int attemptCap = cfg.getDailyAttemptCap();

        Map<String, Object> today0 = new LinkedHashMap<>();
        today0.put("attempts", attempts);
        today0.put("succeeded", ok);
        today0.put("failed", failed);
        today0.put("running", running);
        today0.put("tokensIn", tokensIn);
        today0.put("tokensOut", tokensOut);
        today0.put("avgLatencyMs", okLatency);

        Map<String, Object> caps0 = new LinkedHashMap<>();
        caps0.put("dailyCap", cfg.getDailyCap());
        caps0.put("remaining", Math.max(0, cfg.getDailyCap() - ok));
        caps0.put("attemptCap", attemptCap);
        caps0.put("attemptRemaining", attemptCap <= 0 ? -1 : Math.max(0, attemptCap - attempts));

        List<Map<String, Object>> fails = new ArrayList<>();
        for (AgentRunStore.FailureRow f : runs.recentFailures(5)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", f.at());
            m.put("actor", f.actor());
            m.put("error", f.error());
            fails.add(m);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("day", today.toString());
        body.put("today", today0);
        body.put("caps", caps0);
        body.put("concurrency", Map.of("limit", gate.limit(), "inUse", gate.inUse()));
        body.put("recentFailures", fails);
        return ResponseEntity.ok(body);
    }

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
