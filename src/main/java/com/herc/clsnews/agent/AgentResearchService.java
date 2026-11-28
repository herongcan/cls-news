package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 自由提问的编排：模型自己决定「查什么、查几次」，最后给一段带引用的回答。
 *
 * <p>骨架是「多轮循环」——模型决定要不要查、查什么、查几轮，而不是一次性喂完材料
 * 等一段结论。所以这里没有缓存 / 增量：「同一水位线已经算过」对自由文本不成立，
 * 同一个问题问两次就该答两次。
 *
 * <h2>循环的安全网（三层，缺一不可）</h2>
 * <ol>
 *   <li><b>轮数上限</b>：最多 {@value #MAX_TOOL_ROUNDS} 轮工具调用。探针实测一次工具调用
 *       约几百 token、1 秒级，3 轮足够覆盖「追溯对比」这类真实需求，再多就是失控。</li>
 *   <li><b>无进展检测</b>：模型连续两轮「没调工具、也没给正文」，说明它卡住了，
 *       再喂一轮也只会烧 token，直接中止。</li>
 *   <li><b>引用白名单</b>：模型只能引用工具<b>真的返回过</b>的 id。它查了「英伟达」，
 *       就能引用那批结果里的 id；引用一个它没查到的 id，会被剥掉 ——
 *       {@link ResearchAnswer#extract} 是这道「防编造」的闸。</li>
 * </ol>
 */
@Service
public class AgentResearchService {

    private static final Logger log = LoggerFactory.getLogger(AgentResearchService.class);

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter ID_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss").withZone(ZONE);

    /** 最多几轮工具调用。3 轮：覆盖「追溯对比」够了，再多是失控。 */
    static final int MAX_TOOL_ROUNDS = 3;

    /** 问题长度上限。自由提问的检索决策由模型做，给它 500 字足够，再长是粘贴全文。 */
    static final int MAX_QUESTION = 500;

    /**
     * 轮数用尽时的收束指令。
     *
     * <p><b>为什么必须有这句</b>：2026-11-28 实测，3 轮工具用完后模型仍会继续要工具
     * （「英伟达最近怎么了」连查 3 轮、第 4 轮还想查），而我们只读它的 {@code content}——
     * 空正文 ⇒ 判「没能给出有依据的回答」。用户看到的是「拒答」，其实它查到的材料
     * 已经够写两段话了。把工具从选项里拿掉、再说一句「直接作答」，这一轮就一定会落在正文上。
     */
    static final String FORCE_ANSWER = """
            （检索预算已用尽。请只根据上面已经查到的电报内容，直接回答用户的问题，
            不要再调用任何工具。没查到的部分就明说没有，不要编。）""";

    /** 收束那一轮仍然空手时的第二次、也是最后一次逼问。措辞更强硬：只要正文。 */
    static final String FORCE_ANSWER_HARD =
            "请直接输出回答正文。不要调用工具，不要解释你要做什么，不要复述任务。";

    /**
     * 系统提示词。核心是三条纪律，每条都对应一个真实翻车形态：
     * <ul>
     *   <li><b>只答库里有的</b> —— 模型会拿训练记忆编「我记得英伟达那天…」</li>
     *   <li><b>引用必须来自工具返回</b> —— 模型会编一个看似合理的 {@code [[id]]}</li>
     *   <li><b>查不到就明说</b> —— 模型搜 0 条时倾向于硬编一个答案</li>
     * </ul>
     */
    static final String SYSTEM = """
            你是「实时资讯助手」，只根据数据库里检索到的财联社电报回答问题。

            你可以用工具（latest_news / search_news / get_news / news_stats）查电报。
            回答规则：
            1. 只回答库里真实存在的电报内容，不要用你的训练记忆编造。
            2. 引用某条电报时，在句末用 [[id]] 标注它的编号（id 必须来自工具返回，不能自己编）。
            3. 查不到相关电报，就直接说「库里没有相关的电报」，不要硬凑。
            4. 回答要连贯、简洁，用中文；先给结论，再给支撑。
            5. 需要追溯对比（比如「和上周比」）时，自己决定要查几次、怎么查。
               一般 1–2 次检索就够：拿到能回答的材料就立刻作答，不要反复换关键词试探 ——
               轮数会因此耗尽，最后反而一个字都写不出来。
            6. 如果问题里有指代（「那第二条」「上面说的」「再往前呢」），
               它指的是 system 里「本会话此前的提问记录」中最近一轮的内容；
               按那轮的结论和引用编号去理解，不确定时用 get_news 把那条原文查出来再答。""";

    private final AgentRunStore runs;
    private final ResearchLlm llm;
    private final ToolRegistry tools;
    private final AppProps props;
    private final ObjectMapper mapper;
    /**
     * 供应商能力。构造时算一次：它是静态配置，不该每次提问都重新解释一遍 yml。
     *
     * <p>不注入成 bean，是因为它只有这一处消费 —— 为一个 record 加一层装配，
     * 换来的只是多一个要维护的构造参数。
     */
    private final ProviderCaps caps;

    public AgentResearchService(AgentRunStore runs, ResearchLlm llm, ToolRegistry tools,
                                AppProps props, ObjectMapper mapper) {
        this.runs = runs;
        this.llm = llm;
        this.tools = tools;
        this.props = props;
        this.mapper = mapper;
        this.caps = ProviderCaps.from(props.getAgent());

        // running 是进程内状态，重启后不可能是真的还在跑。这条复位原先挂在模板主线的
        // 构造器上，主线下线后挪到这里 —— 不挪的话，容器被 kill 留下的 running 行
        // 会永远挂着，库里一直显示「生成中」，而配额只数 succeeded，账上又看不出来。
        int stuck = runs.resetStuck();
        if (stuck > 0) {
            log.warn("发现 {} 次上次未完成的提问，状态已复位", stuck);
        }
    }

    /** 供应商能力，给 {@code /api/agent/provider} 用。 */
    public ProviderCaps caps() {
        return caps;
    }

    /** 实际在跑的模型名。health 里要显示它 —— 「线上到底跑的哪个模型」不能靠猜。 */
    public String modelName() {
        return llm.modelName();
    }

    /**
     * 上一次渠道探针结果。0 成本，GET 可以反复打。
     *
     * <p>实现不支持探针时也返回 {@link ProviderProbe#never()}，界面显示「还没探测过」，
     * 而不是空对象 —— 空对象会让人以为探过了但没结论。
     */
    public ProviderProbe lastProbe() {
        ProviderProbe p = llm.lastProbe();
        return p == null ? ProviderProbe.never() : p;
    }

    /**
     * 真调一次模型核对 function calling 是否可用。<b>花约 1 分钱，只能显式触发。</b>
     *
     * <p>触发入口在 {@code POST /api/agent/provider/probe}，且限可写角色 ——
     * 这是一个"花钱的按钮"，不该让游客或只读账号点。
     */
    public ProviderProbe probeTools() {
        ProviderProbe p = llm.probeTools();
        return p == null ? ProviderProbe.never() : p;
    }

    /**
     * 一次自由提问。
     *
     * @param question 用户问题
     * @param threadId 会话 id；为空表示开一个新会话（返回值里会给新的）
     * @param actor    谁问的，记账用
     * @param actorCap 该角色的独立日额度，null = 只受全站上限约束
     * @param sink     过程推送口（SSE 用），可为 {@link Proc#NOOP}
     */
    public Result ask(String question, String threadId, String actor, Integer actorCap, Proc.Sink sink) {
        AppProps.Agent cfg = props.getAgent();
        if (!cfg.isEnabled()) {
            throw new AgentException(503, "DISABLED", "自由提问已关闭（app.agent.enabled=false）");
        }
        if (!llm.ready()) {
            throw new AgentException(503, "NOT_READY", "模型未就绪，检查 API key 是否配置");
        }
        if (!caps.canResearch()) {
            throw new AgentException(503, "PROVIDER_NO_TOOLS",
                    "当前模型（" + caps.provider() + "）不支持工具调用，自由提问用不了");
        }
        String q = question == null ? "" : question.trim();
        if (q.isEmpty()) {
            throw new AgentException(400, "NO_QUESTION", "问题不能为空");
        }
        if (q.length() > MAX_QUESTION) {
            q = q.substring(0, MAX_QUESTION);
        }
        checkQuota(cfg, actor, actorCap);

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
        try {
            // 引用白名单：工具返回过的所有 id。只有这些 id 能被模型引用。
            // 历史轮次的引用也预先放行 —— 它们同样是「真的返回过」的 id，
            // 不放行的话，「那第二条呢」答对了也会被剥成零引用。
            ThreadMemory.Built memory = ThreadMemory.build(
                    runs.recentTurns(thread, ThreadMemory.KEEP + ThreadMemory.FOLD_LIST + 2));
            Set<Long> allowed = new LinkedHashSet<>(memory.refs());

            List<ResearchLlm.Message> messages = new ArrayList<>();
            // 会话记录拼进同一条 system：连续多条 system 在部分渠道上会被合并或报错，
            // 而它是背景信息、不是用户说的话，也不该混进 user 消息里。
            messages.add(ResearchLlm.Message.system(
                    memory.empty() ? SYSTEM : SYSTEM + "\n\n" + memory.text()));
            messages.add(ResearchLlm.Message.user(q));

            int tokensIn = 0;
            int tokensOut = 0;
            int rounds = 0;
            int stalls = 0;
            String finalText = "";

            // AgentLoop：模型决定「调工具」还是「回答」，循环直到回答或触顶。
            //
            // 轮数语义：最多 MAX_TOOL_ROUNDS 轮「工具调用」。第 round 轮 chat 之后，
            // 若 round 还没到顶且模型要工具，就执行工具再进下一轮；到了最后一轮
            // （round == MAX），**连工具都不再传**，只让它作答 —— 这一轮若是还带着
            // 工具，模型会把「再查一次」当成合法的下一步，正文继续是空的。
            for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
                boolean last = round == MAX_TOOL_ROUNDS;
                proc.add(Step.of("think", "分析", "第 " + (round + 1) + " 轮"));
                if (last) {
                    messages.add(ResearchLlm.Message.user(FORCE_ANSWER));
                }
                // 每轮都开流：正文增量直接透传给前端（工具轮不会吐正文，所以不会
                // 「先流一段答案又跑去查库」）。攒全的 content 仍由 Turn 返回，落库仍用它
                ResearchLlm.Turn turn = llm.chat(messages, last ? null : tools.toolsSchema(), proc::delta);
                tokensIn += turn.tokensIn();
                tokensOut += turn.tokensOut();

                if (!last && turn.wantsTools()) {
                    rounds++;
                    // 模型要查东西：先回灌 assistant(tool_calls)，再逐个执行工具、回灌结果
                    messages.add(ResearchLlm.Message.assistantTools(turn.toolCalls()));
                    for (ResearchLlm.ToolCall call : turn.toolCalls()) {
                        String result;
                        try {
                            result = tools.execute(call.name(), call.arguments());
                            collectIds(result, allowed);
                            proc.add(new Step("tool", "检索", call.name(),
                                    "查「" + call.arguments() + "」"));
                        } catch (Exception e) {
                            // 工具执行失败：把错误回灌给模型，让它自己纠正参数重试
                            result = "工具调用失败：" + e.getMessage();
                            proc.add(new Step("tool", "检索", call.name(), "失败：" + e.getMessage()));
                        }
                        messages.add(ResearchLlm.Message.tool(call.id(), result));
                    }
                    continue;
                }

                // 到顶了，或模型给了正文：把 content 当最终态
                finalText = turn.content();
                if (!finalText.isBlank()) {
                    break;
                }
                // 空正文（模型到顶还想调工具，或真的空手）：无进展，最多再试一轮就停
                stalls++;
                if (stalls >= 2) {
                    log.warn("自由提问连续无进展 run={} round={}", runId, round + 1);
                    break;
                }
            }

            // 收束兜底：上面最后一次带 tools 的调用若仍空手，这里再逼一次（无工具）。
            // 「模型把 tool_calls 当正文回」是真出现过的形态，只用一句提示救不回来，
            // 所以这一轮措辞更硬、且只留正文这一条路。
            if (finalText.isBlank()) {
                proc.add(Step.of("answer", "收束", "强制作答"));
                messages.add(ResearchLlm.Message.user(FORCE_ANSWER_HARD));
                ResearchLlm.Turn t = llm.chat(messages, null, proc::delta);
                tokensIn += t.tokensIn();
                tokensOut += t.tokensOut();
                finalText = t.content();
            }

            // 引用校验：只留工具真的返回过的 id
            ResearchAnswer answer = ResearchAnswer.extract(finalText, allowed);
            int mentioned = ResearchAnswer.allMentionedIds(finalText).size();
            int stripped = mentioned - answer.refs().size();

            proc.add(Steps.citeLike(answer.refs().size(), stripped));

            if (answer.empty()) {
                long ms = System.currentTimeMillis() - started;
                runs.markFailed(runId, "模型未给出有效回答（rounds=" + rounds + "）",
                        tokensIn, tokensOut, ms);
                runs.stampSteps(runId, json(proc.list()));
                // 走到这里说明连「不带工具的强制作答」都是空的，不是没材料，是模型没说
                throw new AgentException(502, "EMPTY_ANSWER",
                        "这次没生成出回答（检索 " + rounds + " 次），换个问法再试试");
            }

            runs.markResearchSucceeded(runId, json(answer), tokensIn, tokensOut,
                    llm.modelName(), System.currentTimeMillis() - started);
            runs.stampSteps(runId, json(proc.list()));
            log.info("自由提问成功 run={} rounds={} tokens={}+{} refs={} stripped={}",
                    runId, rounds, tokensIn, tokensOut, answer.refs().size(), stripped);
            return new Result(runId, thread, "succeeded", answer, rounds, tokensIn, tokensOut,
                    System.currentTimeMillis() / 1000, llm.modelName(), proc.list());
        } catch (AgentException e) {
            throw e;
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - started;
            String detail = String.valueOf(e.getMessage());
            runs.markFailed(runId, detail, 0, 0, ms);
            log.warn("自由提问失败 run={}：{}", runId, detail);
            throw new AgentException(502, "MODEL_ERROR", "模型调用失败，稍后再试");
        }
    }

    // ---------------------------------------------------------------- 内部

    /** key 配好了才为 true。给流式接口开流前判用 —— 没配就该 503，不该开流再报错。 */
    public boolean llmReady() {
        return llm.ready();
    }

    /**
     * 开流前的门：开关 + 供应商能力 + 配额。不取数、0 token，毫秒级。
     *
     * <p>和 {@link #ask} 头部的检查同义，只是不真跑 —— SSE 一旦开流响应头就 200 了，
     * 之后想报「没额度」只能塞事件里。所以这里先拦一道。
     */
    public void preflight(String actor, Integer actorCap) {
        AppProps.Agent cfg = props.getAgent();
        if (!cfg.isEnabled()) {
            throw new AgentException(503, "DISABLED", "自由提问已关闭（app.agent.enabled=false）");
        }
        if (!caps.canResearch()) {
            throw new AgentException(503, "PROVIDER_NO_TOOLS",
                    "当前模型（" + caps.provider() + "）不支持工具调用，自由提问用不了");
        }
        checkQuota(cfg, actor, actorCap);
    }

    /** 从工具结果里收集所有新闻 id，扩进引用白名单。 */
    private void collectIds(String result, Set<Long> allowed) {
        if (result == null) {
            return;
        }
        // 工具输出里每条新闻以 #id 开头，用正则抽
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^#(\\d+)\\b").matcher(result);
        while (m.find()) {
            allowed.add(Long.parseLong(m.group(1)));
        }
    }

    private void checkQuota(AppProps.Agent cfg, String actor, Integer actorCap) {
        long dayStart = java.time.LocalDate.now(ZONE).atStartOfDay(ZONE).toEpochSecond();
        long total = runs.countSucceededSince(dayStart, null);
        if (total >= cfg.getDailyCap()) {
            throw new AgentException(429, "CAPPED",
                    "全站今日生成已 " + total + " 次（上限 " + cfg.getDailyCap() + "），明天再试");
        }
        if (actorCap != null && actor != null && runs.countSucceededSince(dayStart, actor) >= actorCap) {
            throw new AgentException(429, "CAPPED",
                    "本账号今日 " + actorCap + " 次已用完，明天再试");
        }
    }

    private String json(Object o) {
        try {
            return mapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new AgentException(500, "SERIALIZE_ERROR", "结果序列化失败：" + e.getMessage());
        }
    }

    private static String actorOr(String actor) {
        return actor == null || actor.isBlank() ? "unknown" : actor;
    }

    private static String newRunId() {
        return "r_" + ID_STAMP.format(Instant.now()) + "_"
                + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x10000));
    }

    /**
     * 新会话 id。前缀 {@code t_} 与 run 的 {@code r_} 区分开，日志里一眼能看出是哪个层级。
     */
    private static String newThreadId() {
        return "t_" + ID_STAMP.format(Instant.now()) + "_"
                + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x10000));
    }

    /**
     * 一次 research 的结果。
     *
     * @param runId     run id
     * @param threadId  会话 id。前端必须存下来，下一次追问带回去 —— 不带就是新会话
     * @param status    succeeded
     * @param answer    最终回答（自然语言 + 引用）
     * @param rounds    实际执行的工具调用轮数
     * @param tokensIn  累计输入 token
     * @param tokensOut 累计输出 token
     * @param generatedAt 生成时间，epoch 秒
     * @param model     模型自报名
     * @param steps     过程步骤
     */
    public record Result(String runId, String threadId, String status, ResearchAnswer answer,
                         int rounds, int tokensIn, int tokensOut, long generatedAt, String model,
                         List<Step> steps) {
    }
}
