package com.herc.clsnews.agent;

import com.herc.clsnews.error.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.metrics.AiMetrics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

@Service
@Slf4j
public class AgentResearchService {

    private static final DateTimeFormatter ID_PATTERN = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");

    static final int MAX_QUESTION = 500;

    static final String FORCE_ANSWER = """
            （检索预算已用尽。请只根据上面已经查到的电报内容，直接回答用户的问题，
            不要再调用任何工具。没查到的部分就明说没有，不要编。）""";

    static final String FORCE_ANSWER_HARD =
            "请直接输出回答正文。不要调用工具，不要解释你要做什么，不要复述任务。";

    private final AgentRunStore runs;
    private final ResearchLlm llm;
    private final ToolRegistry tools;
    private final PromptComposer prompts;
    private final Clock clock;
    private final DateTimeFormatter idStamp;
    private final AppProps props;
    private final ObjectMapper mapper;
    private final ProviderCaps caps;
    private final AgentGate gate;
    private final ToolRound toolRound;
    private final AiMetrics metrics;

    public AgentResearchService(AgentRunStore runs, ResearchLlm llm, ToolRegistry tools,
                                PromptComposer prompts, AppProps props, ObjectMapper mapper,
                                AgentGate gate, Clock clock, AiMetrics metrics) {
        this.runs = runs;
        this.llm = llm;
        this.tools = tools;
        this.prompts = prompts;
        // 时间戳跟着业务时区走：run/thread id 里的时分秒是给排查用的，得和日志、看板同一时区
        this.clock = clock;
        this.idStamp = ID_PATTERN.withZone(clock.getZone());
        this.props = props;
        this.mapper = mapper;
        this.gate = gate;
        this.metrics = metrics;
        this.caps = ProviderCaps.from(props.getAgent());
        // 只包一层 tools：构造签名不必跟着变，测试里的装配点也就不用改
        this.toolRound = new ToolRound(tools);

        // running 是进程内状态，重启后不可能是真的还在跑。这条复位原先挂在模板主线的
        // 构造器上，主线下线后挪到这里 —— 不挪的话，容器被 kill 留下的 running 行
        // 会永远挂着，库里一直显示「生成中」，而配额只数 succeeded，账上又看不出来。
        int stuck = runs.resetStuck();
        if (stuck > 0) {
            log.warn("发现 {} 次上次未完成的提问，状态已复位", stuck);
        }
    }

    public ProviderCaps caps() {
        return caps;
    }

    public String modelName() {
        return llm.modelName();
    }

    public Result ask(String question, String threadId, String actor, Integer actorCap, Proc.Sink sink) {
        AppProps.Agent cfg = props.getAgent();
        if (!cfg.isEnabled()) {
            throw new ApiException(503, "DISABLED", "自由提问已关闭（app.agent.enabled=false）");
        }
        if (!llm.ready()) {
            throw new ApiException(503, "NOT_READY", "模型未就绪，检查 API key 是否配置");
        }
        if (!caps.canResearch()) {
            throw new ApiException(503, "PROVIDER_NO_TOOLS",
                    "当前模型（" + caps.provider() + "）不支持工具调用，自由提问用不了");
        }
        // 所有工具 Bean 都被条件关掉时（比如整站只留分析、检索全禁），这里必须明说。
        // 否则循环带着空 schema 跑，模型没有可调用的东西，最后以"没生成出回答"收场，
        // 而真正原因（没有工具）被埋在最底下
        if (tools.isEmpty()) {
            throw new ApiException(503, "PROVIDER_NO_TOOLS", "当前没有可用的检索工具，自由提问用不了");
        }
        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) {
            throw new ApiException(400, "NO_QUESTION", "问题不能为空");
        }
        if (q.length() > MAX_QUESTION) {
            q = q.substring(0, MAX_QUESTION);
        }
        checkQuota(cfg, actor, actorCap);
        if (!gate.tryEnter()) {
            throw new ApiException(429, "BUSY", "同时提问的人太多，稍等几秒再试");
        }
        try {
            return loop(q, threadId, actor, sink);
        } finally {
            gate.leave();
        }
    }

    private Result loop(String q, String threadId, String actor, Proc.Sink sink) {
        // 会话：前端没带就开一个新的。id 由后端签发（而不是前端造），
        // 是为了让「一条 run 属于哪个会话」在库里永远有据可查 —— 前端生成的 id
        // 一旦用了不规范字符，SQL 里看着正常、前端拼 URL 时才发现要转义。
        String thread = (threadId == null || threadId.isBlank()) ? newThreadId() : threadId.trim();

        Proc proc = new Proc(sink);
        String runId = newRunId();
        // 先取上一轮再插本轮，否则 parent 会指向自己
        String parent = runs.lastRunInThread(thread);
        runs.insertResearchRunning(runId, q, actorOr(actor), thread, parent);

        long started = System.currentTimeMillis();
        // 计数提到 try 外才能被 catch 用上：失败的 run 一样烧了 token，
        // 只记 0 会让用量报表把最贵的那部分漏掉
        int tokensIn = 0;
        int tokensOut = 0;
        try {
            // 引用白名单：工具返回过的所有 id。只有这些 id 能被模型引用。
            // 历史轮次的引用也预先放行 —— 它们同样是「真的返回过」的 id，
            // 不放行的话，「那第二条呢」答对了也会被剥成零引用。
            ThreadMemory.Built memory = ThreadMemory.build(
                    runs.recentTurns(thread, ThreadMemory.KEEP + ThreadMemory.FOLD_LIST + 2));
            Set<Long> allowed = new LinkedHashSet<>(memory.refs());

            // 会话记录拼进同一条 system（理由在 Conversation 的类注释里），
            // 后面的催答、工具请求、工具结果也都只经由它追加
            Conversation conv = Conversation.open(prompts.system(), memory, q);

            int rounds = 0;
            int stalls = 0;
            String finalText = "";

            // AgentLoop：模型决定「调工具」还是「回答」，循环直到回答或触顶。
            //
            // 轮数语义：最多 Rounds.MAX_TOOL_ROUNDS 轮「工具调用」。第 round 轮 chat 之后，
            // 若 round 还没到顶且模型要工具，就执行工具再进下一轮；到了最后一轮
            // （round == MAX），**连工具都不再传**，只让它作答 —— 这一轮若是还带着
            // 工具，模型会把「再查一次」当成合法的下一步，正文继续是空的。
            // 「该不该带工具 / 拿到回复往哪走」本身在 Rounds 里，可单独参数化验证。
            for (int round = 0; round <= Rounds.MAX_TOOL_ROUNDS; round++) {
                proc.add(Step.of("think", "分析", "第 " + (round + 1) + " 轮"));
                if (Rounds.needsForceNote(round)) {
                    conv.nudge(FORCE_ANSWER);
                }
                // 每轮都开流：正文增量直接透传给前端（工具轮不会吐正文，所以不会
                // 「先流一段答案又跑去查库」）。攒全的 content 仍由 Turn 返回，落库仍用它
                ResearchLlm.Turn turn = llm.chat(conv.all(),
                        Rounds.offersTools(round) ? tools.toolsSchema() : null, proc::delta);
                tokensIn += turn.tokensIn();
                tokensOut += turn.tokensOut();

                Rounds.Move move = Rounds.decide(round, turn.wantsTools(),
                        turn.content() == null || turn.content().isBlank(), stalls);

                if (move == Rounds.Move.CALL_TOOLS) {
                    rounds++;
                    // 执行 + 回灌整轮交给 ToolRound：它保证 assistant 先于 tool、
                    // 每个调用恰好一条结果，单个工具失败也不打断本轮
                    allowed.addAll(toolRound.run(turn, conv, proc));
                    continue;
                }

                // 到顶了，或模型给了正文：把 content 当最终态
                if (move == Rounds.Move.ANSWER) {
                    finalText = turn.content();
                    break;
                }

                // 空正文（模型到顶还想调工具，或真的空手）：记一次，攒到 STALL_LIMIT 就停。
                // 计数只在工具轮里不动、不会清零 —— 所以它是「空手几轮」，不是「连续几次」
                stalls++;
                if (move == Rounds.Move.GIVE_UP) {
                    log.warn("自由提问连续无进展 run={} round={}", runId, round + 1);
                    break;
                }
            }

            // 收束兜底：上面最后一次带 tools 的调用若仍空手，这里再逼一次（无工具）。
            // 「模型把 tool_calls 当正文回」是真出现过的形态，只用一句提示救不回来，
            // 所以这一轮措辞更硬、且只留正文这一条路。
            if (finalText.isBlank()) {
                proc.add(Step.of("answer", "收束", "强制作答"));
                conv.nudge(FORCE_ANSWER_HARD);
                ResearchLlm.Turn t = llm.chat(conv.all(), null, proc::delta);
                tokensIn += t.tokensIn();
                tokensOut += t.tokensOut();
                finalText = t.content();
            }

            // 引用校验：只留工具真的返回过的 id。一次扫描同时得到「有效引用」和
            // 「剔掉几个」，两者口径一致（细节在 CitationCheck）
            CitationCheck.Result cited = CitationCheck.check(finalText, allowed);
            ResearchAnswer answer = cited.answer();

            proc.add(Steps.citeLike(answer.refs().size(), cited.stripped()));

            if (answer.empty()) {
                long ms = System.currentTimeMillis() - started;
                runs.markFailed(runId, "模型未给出有效回答（rounds=" + rounds + "）",
                        tokensIn, tokensOut, ms);
                metrics.agentRun(false);
                runs.stampSteps(runId, json(proc.list()));
                // 走到这里说明连「不带工具的强制作答」都是空的，不是没材料，是模型没说
                throw new ApiException(502, "EMPTY_ANSWER",
                        "这次没生成出回答（检索 " + rounds + " 次），换个问法再试试");
            }

            runs.markResearchSucceeded(runId, json(answer), tokensIn, tokensOut,
                    llm.modelName(), System.currentTimeMillis() - started);
            metrics.agentRun(true);
            runs.stampSteps(runId, json(proc.list()));
            log.info("自由提问成功 run={} rounds={} tokens={}+{} refs={} stripped={}",
                    runId, rounds, tokensIn, tokensOut, answer.refs().size(), cited.stripped());
            return new Result(runId, thread, "succeeded", answer, rounds, tokensIn, tokensOut,
                    clock.millis() / 1000, llm.modelName(), proc.list());
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - started;
            String detail = String.valueOf(e.getMessage());
            runs.markFailed(runId, detail, tokensIn, tokensOut, ms);
            metrics.agentRun(false);
            log.warn("自由提问失败 run={}：{}", runId, detail);
            throw new ApiException(502, "MODEL_ERROR", "模型调用失败，稍后再试");
        }
    }

    // ---------------------------------------------------------------- 内部

    public boolean llmReady() {
        return llm.ready();
    }

    public void preflight(String actor, Integer actorCap) {
        AppProps.Agent cfg = props.getAgent();
        if (!cfg.isEnabled()) {
            throw new ApiException(503, "DISABLED", "自由提问已关闭（app.agent.enabled=false）");
        }
        if (!caps.canResearch()) {
            throw new ApiException(503, "PROVIDER_NO_TOOLS",
                    "当前模型（" + caps.provider() + "）不支持工具调用，自由提问用不了");
        }
        checkQuota(cfg, actor, actorCap);
    }

    private void checkQuota(AppProps.Agent cfg, String actor, Integer actorCap) {
        long dayStart = LocalDate.now(clock).atStartOfDay(clock.getZone()).toEpochSecond();
        long total = runs.countSucceededSince(dayStart, null);
        if (total >= cfg.getDailyCap()) {
            throw new ApiException(429, "CAPPED",
                    "全站今日生成已 " + total + " 次（上限 " + cfg.getDailyCap() + "），明天再试");
        }
        if (actorCap != null && actor != null && runs.countSucceededSince(dayStart, actor) >= actorCap) {
            throw new ApiException(429, "CAPPED",
                    "本账号今日 " + actorCap + " 次已用完，明天再试");
        }
        // 成功额度管体验，尝试额度管账单：失败的 run 同样打满 4 轮模型调用，
        // 只数 succeeded 时「一直失败」是条不封顶的免费通道
        int attemptCap = cfg.getDailyAttemptCap();
        if (attemptCap > 0) {
            long attempts = runs.countAttemptsSince(dayStart, null);
            if (attempts >= attemptCap) {
                throw new ApiException(429, "CAPPED",
                        "全站今日提问已达 " + attempts + " 次（上限 " + attemptCap + "，含失败），明天再试");
            }
        }
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new ApiException(500, "SERIALIZE_ERROR", "结果序列化失败：" + e.getMessage());
        }
    }

    private static String actorOr(String actor) {
        return actor == null || actor.isBlank() ? "unknown" : actor;
    }

    private String newRunId() {
        return "r_" + idStamp.format(Instant.now(clock)) + "_"
                + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x10000));
    }

    private String newThreadId() {
        return "t_" + idStamp.format(Instant.now(clock)) + "_"
                + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x10000));
    }

    public record Result(String runId, String threadId, String status, ResearchAnswer answer,
                         int rounds, int tokensIn, int tokensOut, long generatedAt, String model,
                         List<Step> steps) {
    }
}
