package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * {@code agent_run} 的读写。自由问答的每一轮都从这里进、从这里出。
 *
 * <p>这张表承担两个职责：
 * <ul>
 *   <li><b>结果快照</b>：{@code answer_json} 让「关掉浮层再打开」能直接看，
 *       也让历史会话列表不必另建一张表。</li>
 *   <li><b>配额账本</b>：数 {@code status='succeeded'} 的行就是「今天成功回答了几次」。
 *       不另建额度表的原因见 {@link #countSucceededSince}。</li>
 * </ul>
 *
 * <p>模板主线下线后，表里的 {@code template_id} / {@code strategy} / {@code base_run_id}
 * 等列不再由新记录填写，但保留在表结构里：历史数据还要能读，
 * 删列是破坏性迁移，收益只是少几列 null。
 *
 * <p><b>{@code trigger} 必须带双引号</b>：它是 SQLite 关键字。
 */
@Repository
public class AgentRunStore {

    /** 别名 {@code r}：{@link #ROW} 与各处 SQL 共用同一份列清单，加字段只改一处。 */
    private static final String COLUMNS = """
            r.id, r.kind, r.template_id, r.window_key, r.strategy, r.base_run_id, r.watermark, r.status,
            r.answer_json, r.citations_json, r.steps_json, r.candidates, r.tokens_in,
            r.tokens_out, r.model, r.created_at
            """;

    private static final RowMapper<RunRow> ROW = (rs, i) -> new RunRow(
            rs.getString("id"),
            rs.getString("kind"),
            rs.getString("template_id"),
            rs.getString("window_key"),
            rs.getString("strategy"),
            rs.getString("base_run_id"),
            rs.getLong("watermark"),
            rs.getString("status"),
            rs.getString("answer_json"),
            rs.getString("citations_json"),
            rs.getString("steps_json"),
            rs.getInt("candidates"),
            rs.getInt("tokens_in"),
            rs.getInt("tokens_out"),
            rs.getString("model"),
            rs.getLong("created_at"));

    private final JdbcTemplate jdbc;

    /**
     * 只读解析历史行用的 mapper。
     *
     * <p>为什么是静态常量而不是构造注入：它无状态、配置后线程安全，且这里不做任何
     * 自定义配置（Spring 那个 {@code ObjectMapper} bean 的定制对本类的读操作没有意义）。
     * 构造注入会让 9 处测试的 {@code new AgentRunStore(jdbc)} 全部改签名，
     * 换来的只是"依赖被显式声明"这一点形式收益。
     */
    private static final ObjectMapper JSON = new ObjectMapper();

    public AgentRunStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        // 老库没有 steps_json（这一列是「过程」功能加的）。SQLite 的 ALTER TABLE
        // 没有 ADD COLUMN IF NOT EXISTS，重复执行会抛错，所以吞掉 —— 与 analysis_call
        // 补 actor 列是同一套做法。表还不存在时这里也会失败，随后 schema.sql 会带着新列建表。
        try {
            jdbc.execute("ALTER TABLE agent_run ADD COLUMN steps_json TEXT");
        } catch (Exception ignored) {
            // 已经有了
        }
    }

    /**
     * 补写「过程」。独立于终态写入，是为了不改动 {@link #markFailed} /
     * {@link #markResearchSucceeded} 那几处已有的调用契约 —— 那些调用点有各自的 token
     * 记账含义，为了多带一列去改签名，很容易在某次改动里把 token 传错。
     *
     * @param stepsJson null 时不覆盖：老数据没有过程，不应该被清成空
     */
    public void stampSteps(String runId, String stepsJson) {
        if (stepsJson == null || stepsJson.isBlank()) {
            return;
        }
        jdbc.update("UPDATE agent_run SET steps_json = ? WHERE id = ?", stepsJson, runId);
    }

    /**
     * 标失败。{@code tokens_in/out} 如实记 —— 失败也经常已经把 token 花出去了
     * （超时、截断、空正文都发生在模型返回之后）。
     */
    public void markFailed(String id, String error, int tokensIn, int tokensOut, long latencyMs) {
        jdbc.update("""
                UPDATE agent_run
                   SET status='failed', error=?, tokens_in=?, tokens_out=?, latency_ms=?, finished_at=?
                 WHERE id=?
                """, clip(error, 500), tokensIn, tokensOut, latencyMs, now(), id);
    }

    public Optional<RunRow> findById(String id) {
        List<RunRow> rows = jdbc.query("""
                SELECT %s FROM agent_run r WHERE r.id = ?
                """.formatted(COLUMNS), ROW, id);
        return rows.stream().findFirst();
    }

    /**
     * 今天成功生成了几次（配额账本）。
     *
     * <p><b>为什么不建额度表</b>：扣减规则和 run 的状态几乎一一对应 ——
     * 成功扣 1、失败不扣。直接数 {@code status='succeeded'} 的行，规则和实现天然一致，
     * 而且每一次扣费都能对应到具体的 run 记录，审计时点得开。
     * 另建一张额度表，两边迟早会记岔，且岔了没人发现。
     *
     * @param actor null = 全站总数；非 null = 只数这个账号
     */
    public long countSucceededSince(long sinceEpoch, String actor) {
        if (actor == null) {
            Long v = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM agent_run WHERE status='succeeded' AND created_at >= ?
                    """, Long.class, sinceEpoch);
            return v == null ? 0 : v;
        }
        Long v = jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent_run
                 WHERE status='succeeded' AND created_at >= ? AND trigger_by = ?
                """, Long.class, sinceEpoch, actor);
        return v == null ? 0 : v;
    }

    /**
     * 插入一条 research 的 running 行。
     *
     * <p>research 没有 template_id、不参与任何缓存唯一索引（模板时代那条只覆盖
     * {@code kind='template'} 的索引已不再创建），输入是自由文本 {@code question}。
     * research 也不抢「同一批数据只算一次」的生成权 —— 同一个问题问两次，就该答两次。
     */
    public void insertResearchRunning(String id, String question, String triggerBy,
                                      String threadId, String parentRunId) {
        jdbc.update("""
                INSERT INTO agent_run
                    (id, kind, params_json, thread_id, parent_run_id, "trigger", trigger_by,
                     window_key, strategy, watermark, status, tokens_in, tokens_out, created_at)
                VALUES (?, 'research', ?, ?, ?, 'user', ?, '', 'research', 0, 'running', 0, 0, ?)
                """,
                id, jsonQuestion(question), threadId, parentRunId, triggerBy, now());
    }

    /**
     * 同一会话里最近若干轮的问答，<b>按时间正序返回</b>（最早的在前）。
     *
     * <p>只取 {@code succeeded}：失败那轮没有 {@code answer_json}，也没有可信的引用，
     * 放进记忆等于给模型一段"上次我什么都没说"的噪音。
     *
     * <p>解析失败的行走 {@code 空转} —— 一行坏数据不该让整次提问 500，
     * 记忆本来就是个尽力而为的增强。
     */
    public List<ThreadMemory.Turn> recentTurns(String threadId, int limit) {
        if (threadId == null || threadId.isBlank() || limit <= 0) {
            return List.of();
        }
        List<ThreadMemory.Turn> desc = jdbc.query("""
                SELECT params_json, answer_json
                  FROM agent_run
                 WHERE kind = 'research' AND thread_id = ? AND status = 'succeeded'
                 ORDER BY created_at DESC, id DESC
                 LIMIT ?
                """,
                (rs, i) -> {
                    JsonNode answer = parse(rs.getString("answer_json"));
                    return new ThreadMemory.Turn(
                            questionOf(rs.getString("params_json")),
                            textOf(answer),
                            refsOf(answer));
                }, threadId, limit);
        List<ThreadMemory.Turn> asc = new ArrayList<>(desc);
        Collections.reverse(asc);
        return asc;
    }

    /** 这个会话最近一条 run 的 id，用作追问的 {@code parent_run_id}；没有则 null。 */
    public String lastRunInThread(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return null;
        }
        List<String> ids = jdbc.queryForList("""
                SELECT id FROM agent_run WHERE thread_id = ?
                 ORDER BY created_at DESC, id DESC LIMIT 1
                """, String.class, threadId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    /**
     * 一条历史会话的摘要（历史列表的一行）。
     *
     * @param threadId      会话 id
     * @param startedAt     第一次提问的时间，epoch 秒
     * @param lastAt        最近一次提问的时间
     * @param turns         成功答出来的轮数
     * @param firstQuestion 首问原文 —— 它是这个会话唯一能当标题用的东西
     */
    public record ThreadRow(String threadId, long startedAt, long lastAt, int turns,
                            String firstQuestion) {
    }

    /**
     * 列出历史会话，最近的在前。纯读、0 token。
     *
     * <p><b>只数 {@code succeeded} 的行</b>：首问就失败、一行答案都没有的会话不进列表 ——
     * 点进去是一页空白，比不出现更让人困惑。代价是「开了头但全失败」的会话会整段消失，
     * 这是有意的取舍：历史列表回答的是「我查过什么」，不是「我试过什么」。
     *
     * <p><b>首问用子查询单独取</b>，不把 {@code params_json} 塞进 GROUP BY：
     * SQLite 在 GROUP BY 下取 bare column 的哪一行没有保证，而首问是这个列表的标题，
     * 拿错一行就等于标题写成了别的话题，且这种错不会报错，只会让人觉得「历史乱序了」。
     *
     * @param actor 只列这个账号的会话；null / 空串 = 不过滤（本机排查用）
     * @param limit 最多几条，由调用方夹到合理范围
     */
    public List<ThreadRow> recentThreads(String actor, int limit) {
        String who = actor == null ? "" : actor;
        return jdbc.query("""
                SELECT g.thread_id, g.started_at, g.last_at, g.turns,
                       (SELECT r2.params_json FROM agent_run r2
                         WHERE r2.thread_id = g.thread_id AND r2.kind = 'research'
                           AND r2.status = 'succeeded'
                         ORDER BY r2.created_at ASC, r2.id ASC LIMIT 1) AS first_params
                  FROM (SELECT thread_id, MIN(created_at) AS started_at,
                               MAX(created_at) AS last_at, COUNT(*) AS turns
                          FROM agent_run
                         WHERE kind = 'research' AND status = 'succeeded'
                           AND thread_id IS NOT NULL AND thread_id <> ''
                           AND (? = '' OR trigger_by = ?)
                         GROUP BY thread_id) g
                 ORDER BY g.last_at DESC, g.thread_id DESC
                 LIMIT ?
                """,
                (rs, i) -> new ThreadRow(rs.getString("thread_id"),
                        rs.getLong("started_at"), rs.getLong("last_at"), rs.getInt("turns"),
                        questionOf(rs.getString("first_params"))),
                who, who, Math.max(1, limit));
    }

    /**
     * 一个会话里的完整问答，按时间正序。
     *
     * @param at       这一轮的时间，epoch 秒
     * @param question 提问原文
     * @param text     回答正文（含 {@code [[id]]} 标记，前端自己解析）
     * @param refs     校验通过的引用 id
     */
    public record TalkRow(long at, String question, String text, List<Long> refs) {
    }

    /**
     * 读回一个会话的全部轮次。
     *
     * <p><b>不复用 {@link #recentTurns}</b>，虽然 SQL 很像：那个方法的产物是给模型看的记忆，
     * 有轮数上限、只留结论首句；回看要的是原文 —— 被截断的那半句可能正好是用户想重读的部分。
     * 两者共一份 SQL 的话，迟早会为了其中一方的需求改坏另一方（比如为了记忆省 token
     * 把 LIMIT 调小，历史就无声地少了几轮）。
     *
     * <p>同样只取 {@code succeeded}：失败轮没有 {@code answer_json}，回看时只能显示一个空气泡。
     */
    public List<TalkRow> threadTurns(String threadId) {
        if (threadId == null || threadId.isBlank()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT created_at, params_json, answer_json
                  FROM agent_run
                 WHERE kind = 'research' AND thread_id = ? AND status = 'succeeded'
                 ORDER BY created_at ASC, id ASC
                """,
                (rs, i) -> {
                    JsonNode answer = parse(rs.getString("answer_json"));
                    return new TalkRow(rs.getLong("created_at"),
                            questionOf(rs.getString("params_json")),
                            textOf(answer), refsOf(answer));
                }, threadId);
    }

    private static JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static String questionOf(String paramsJson) {
        JsonNode n = parse(paramsJson);
        String q = n == null ? "" : n.path("question").asText("");
        return q;
    }

    private static String textOf(JsonNode answer) {
        return answer == null ? "" : answer.path("text").asText("");
    }

    private static List<Long> refsOf(JsonNode answer) {
        if (answer == null) {
            return List.of();
        }
        JsonNode arr = answer.path("refs");
        if (!arr.isArray()) {
            return List.of();
        }
        List<Long> out = new ArrayList<>();
        for (JsonNode e : arr) {
            if (e.canConvertToLong()) {
                out.add(e.asLong());
            }
        }
        return out;
    }

    /** research 标成功。answer_json 存 {@code {text, refs}}。 */
    public void markResearchSucceeded(String id, String answerJson, int tokensIn, int tokensOut,
                                      String model, long latencyMs) {
        jdbc.update("""
                UPDATE agent_run
                   SET status='succeeded', answer_json=?, tokens_in=?, tokens_out=?,
                       model=?, latency_ms=?, finished_at=?
                 WHERE id=?
                """, answerJson, tokensIn, tokensOut, model, latencyMs, now(), id);
    }

    private static String jsonQuestion(String q) {
        // params_json 存 question，字段名与文档 §5 一致（{question:'...'}）
        return "{\"question\":\"" + q.replace("\\", "\\\\").replace("\"", "\\\"") + "\"}";
    }

    /**
     * 把上次进程留下的 running 行标成 failed。
     *
     * <p>{@code running} 是一个进程内的临时状态，重启后不可能是真的"仍在运行"。
     * 不清理的话，这些行会永远挂着，且因为配额只数 succeeded，账上看不出来 ——
     * 表现为「库里一直显示生成中，其实早就死了」。
     *
     * @return 清理的行数
     */
    public int resetStuck() {
        return jdbc.update("""
                UPDATE agent_run
                   SET status='failed', error='进程重启，状态复位', finished_at=?
                 WHERE status='running'
                """, now());
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * 一次 run 的结果快照。
     *
     * @param id             runId
     * @param kind           research（模板主线的行保留在库里，不再新增）
     * @param templateId     模板（research 为 null）
     * @param windowKey      窗口键；research 为空串
     * @param strategy       research
     * @param baseRunId      research 为 null
     * @param watermark      生成时的 max(news.id)；research 为 0
     * @param status         running / succeeded / failed
     * @param answerJson     输出契约的 JSON（research 为 {@code {text, refs}}）
     * @param citationsJson  research 为 null（引用在 answer_json 里）
     * @param candidates     research 为 0
     * @param tokensIn       输入 token（如实记录，失败也有）
     * @param tokensOut      输出 token
     * @param model          模型自报名
     * @param createdAt      创建时间，epoch 秒
     */
    public record RunRow(
            String id,
            String kind,
            String templateId,
            String windowKey,
            String strategy,
            String baseRunId,
            long watermark,
            String status,
            String answerJson,
            String citationsJson,
            /** 过程步骤的 JSON 数组；老数据为 null */
            String stepsJson,
            int candidates,
            int tokensIn,
            int tokensOut,
            String model,
            long createdAt) {
    }
}
