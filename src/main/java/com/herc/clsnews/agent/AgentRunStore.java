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

@Repository
public class AgentRunStore {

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

    public void stampSteps(String runId, String stepsJson) {
        if (stepsJson == null || stepsJson.isBlank()) {
            return;
        }
        jdbc.update("UPDATE agent_run SET steps_json = ? WHERE id = ?", stepsJson, runId);
    }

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

    public record ThreadRow(String threadId, long startedAt, long lastAt, int turns,
                            String firstQuestion) {
    }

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

    public record TalkRow(long at, String question, String text, List<Long> refs) {
    }

    // 详情必须和列表用同一套归属口径：thread_id 是可枚举的短串（时间戳 + 4 位 hex），
    // 只按 id 查等于把所有会话都公开了 —— 游客密码写在登录页上，谁都能翻别人的提问
    public List<TalkRow> threadTurns(String threadId, String actor) {
        if (threadId == null || threadId.isBlank()) {
            return List.of();
        }
        String who = actor == null ? "" : actor;
        return jdbc.query("""
                SELECT created_at, params_json, answer_json
                  FROM agent_run
                 WHERE kind = 'research' AND thread_id = ? AND status = 'succeeded'
                   AND (? = '' OR trigger_by = ?)
                 ORDER BY created_at ASC, id ASC
                """,
                (rs, i) -> {
                    JsonNode answer = parse(rs.getString("answer_json"));
                    return new TalkRow(rs.getLong("created_at"),
                            questionOf(rs.getString("params_json")),
                            textOf(answer), refsOf(answer));
                }, threadId, who, who);
    }

    // 成本闸数的是「发起了几次」，不是「成功了几次」：failed 的 run 同样烧掉了
    // 最多 4 轮模型调用，只数 succeeded 等于给失败路径开了个不封顶的钱包
    public long countAttemptsSince(long sinceEpoch, String actor) {
        if (actor == null) {
            Long v = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM agent_run WHERE kind='research' AND created_at >= ?
                    """, Long.class, sinceEpoch);
            return v == null ? 0 : v;
        }
        Long v = jdbc.queryForObject("""
                SELECT COUNT(*) FROM agent_run
                 WHERE kind='research' AND created_at >= ? AND trigger_by = ?
                """, Long.class, sinceEpoch, actor);
        return v == null ? 0 : v;
    }

    public record UsageRow(String status, long count, long tokensIn, long tokensOut,
                           long avgLatencyMs) {
    }

    public List<UsageRow> usageSince(long sinceEpoch) {
        return jdbc.query("""
                SELECT status, COUNT(*) AS n,
                       COALESCE(SUM(tokens_in), 0) AS ti,
                       COALESCE(SUM(tokens_out), 0) AS tokn,
                       COALESCE(CAST(AVG(latency_ms) AS INTEGER), 0) AS ms
                  FROM agent_run
                 WHERE kind = 'research' AND created_at >= ?
                 GROUP BY status
                """,
                (rs, i) -> new UsageRow(rs.getString("status"), rs.getLong("n"),
                        rs.getLong("ti"), rs.getLong("tokn"), rs.getLong("ms")),
                sinceEpoch);
    }

    public record FailureRow(long at, String actor, String error) {
    }

    public List<FailureRow> recentFailures(int limit) {
        return jdbc.query("""
                SELECT created_at, trigger_by, error FROM agent_run
                 WHERE kind = 'research' AND status = 'failed' AND error IS NOT NULL
                 ORDER BY created_at DESC, id DESC
                 LIMIT ?
                """,
                (rs, i) -> new FailureRow(rs.getLong("created_at"),
                        rs.getString("trigger_by"), rs.getString("error")),
                Math.max(1, limit));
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
            String stepsJson,
            int candidates,
            int tokensIn,
            int tokensOut,
            String model,
            long createdAt) {
    }
}
