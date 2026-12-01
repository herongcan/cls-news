package com.herc.clsnews.store;

import com.herc.clsnews.model.News;
import com.herc.clsnews.model.RawItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public class NewsStore {

    private static final RowMapper<News> MAP = NewsStore::map;

    private static final Logger log = LoggerFactory.getLogger(NewsStore.class);

    private final JdbcTemplate jdbc;

    public NewsStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        addActorColumnIfMissing();
        ensureEmbeddingColumn();
    }

    private void ensureEmbeddingColumn() {
        List<Map<String, Object>> cols = jdbc.queryForList("PRAGMA table_info(news)");
        boolean has = cols.stream().anyMatch(c -> "embedding_version".equals(String.valueOf(c.get("name"))));
        if (!has) {
            jdbc.execute("ALTER TABLE news ADD COLUMN embedding_version TEXT");
            log.info("news 已补上 embedding_version 列");
        }
        // 列存在之后才能建：老库执行 schema.sql 时这一列还没有，索引写在脚本里会直接报错
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_news_emb_ver ON news (embedding_version)");
    }

    private void addActorColumnIfMissing() {
        List<Map<String, Object>> cols = jdbc.queryForList("PRAGMA table_info(analysis_call)");
        boolean has = cols.stream().anyMatch(c -> "actor".equals(String.valueOf(c.get("name"))));
        if (!has) {
            jdbc.execute("ALTER TABLE analysis_call ADD COLUMN actor TEXT");
            log.info("analysis_call 已补上 actor 列，历史记录按全站口径统计");
        }
    }

    public int insertIfAbsent(RawItem it) {
        return jdbc.update("""
                INSERT OR IGNORE INTO news
                    (item_id, title, content, url, publish_time, level, stocks_json, created_at)
                VALUES (?,?,?,?,?,?,?,?)
                """,
                it.itemId(), it.title(), it.content(), it.url(),
                it.publishTime(), it.level(), it.stocksJson(), Instant.now().getEpochSecond());
    }

    // 首屏按发布时间倒序，与 id 顺序无关（回填的老条目不能插到前面占位）
    public List<News> latest(int limit) {
        return jdbc.query("SELECT * FROM news ORDER BY publish_time DESC, id DESC LIMIT ?", MAP, limit);
    }

    public List<News> since(long sinceId, int limit) {
        return jdbc.query(
                "SELECT * FROM news WHERE id > ? ORDER BY id ASC LIMIT ?", MAP, sinceId, limit);
    }

    public boolean hasAfter(long id) {
        return !jdbc.queryForList("SELECT 1 FROM news WHERE id > ? LIMIT 1", id).isEmpty();
    }

    // 只有 id 的游标：老客户端（未升级的页面 / 直连 API 的脚本）还会这么传。
    // 它和「按发布时间排序」不一致，补采条目会被跳过——新前端一律传 beforeTime 走下面那个
    public List<News> beforeById(long beforeId, int limit) {
        return jdbc.query(
                "SELECT * FROM news WHERE id < ? ORDER BY publish_time DESC, id DESC LIMIT ?",
                MAP, beforeId, limit);
    }

    public long countBeforeById(long beforeId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM news WHERE id < ?", Long.class, beforeId);
        return n == null ? 0 : n;
    }

    // 排序键是「发布时间 + id」，游标就必须是同一对列。只拿 id 当游标时，
    // 补采的条目（id 大、时间早）会落在游标后面被整段跳过，或者反过来重复返回。
    // 复合比较写成 (time, id) 的字典序：time 相同才比 id，与 ORDER BY 完全一致。
    public List<News> before(long beforeTime, long beforeId, int limit) {
        return jdbc.query("""
                SELECT * FROM news
                 WHERE publish_time < ? OR (publish_time = ? AND id < ?)
                 ORDER BY publish_time DESC, id DESC
                 LIMIT ?
                """, MAP, beforeTime, beforeTime, beforeId, limit);
    }

    public long countBefore(long beforeTime, long beforeId) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM news
                 WHERE publish_time < ? OR (publish_time = ? AND id < ?)
                """, Long.class, beforeTime, beforeTime, beforeId);
        return n == null ? 0 : n;
    }

    public List<News> search(List<String> terms, long beforeTime, long beforeId, int limit) {
        if (terms == null || terms.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("SELECT * FROM news WHERE 1=1");
        List<Object> args = new ArrayList<>(terms.size() * 2 + 4);
        // beforeTime 缺省（老客户端 / Agent 工具）时退回只按 id：不能拿 0 或 MAX 去比时间，
        // 前者会一条都查不到，后者 `publish_time < MAX` 恒真、把 id 条件整个绕过去
        if (beforeTime > 0) {
            sql.append(" AND (publish_time < ? OR (publish_time = ? AND id < ?))");
            args.add(beforeTime);
            args.add(beforeTime);
            args.add(beforeId);
        } else {
            sql.append(" AND id < ?");
            args.add(beforeId);
        }
        for (int i = 0; i < terms.size(); i++) {
            sql.append(" AND (title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\')");
        }
        sql.append(" ORDER BY publish_time DESC, id DESC LIMIT ?");
        for (String t : terms) {
            args.add(t);
            args.add(t);
        }
        args.add(limit);
        return jdbc.query(sql.toString(), MAP, args.toArray());
    }

    public long countSearch(List<String> terms) {
        if (terms == null || terms.isEmpty()) {
            return 0;
        }
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM news WHERE 1=1");
        for (int i = 0; i < terms.size(); i++) {
            sql.append(" AND (title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\')");
        }
        List<Object> args = new ArrayList<>(terms.size() * 2);
        for (String t : terms) {
            args.add(t);
            args.add(t);
        }
        Long n = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    public long maxId() {
        Long n = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM news", Long.class);
        return n == null ? 0 : n;
    }

    public Optional<News> findById(long id) {
        return jdbc.query("SELECT * FROM news WHERE id = ?", MAP, id).stream().findFirst();
    }

    public long count() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM news", Long.class);
        return n == null ? 0 : n;
    }

    public long countByStatus(String status) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM news WHERE analysis_status = ?", Long.class, status);
        return n == null ? 0 : n;
    }

    public List<News> claimPending(int limit) {
        return jdbc.query("""
                UPDATE news SET analysis_status = 'analyzing'
                WHERE id IN (SELECT id FROM news WHERE analysis_status = 'pending' ORDER BY id ASC LIMIT ?)
                RETURNING *
                """, MAP, limit);
    }

    public Optional<News> claimOne(long id) {
        return jdbc.query("""
                UPDATE news SET analysis_status = 'analyzing'
                WHERE id = ? AND analysis_status <> 'analyzing'
                RETURNING *
                """, MAP, id).stream().findFirst();
    }

    public void recordCall(long newsId, String actor) {
        jdbc.update("INSERT INTO analysis_call (ts, news_id, actor) VALUES (?,?,?)",
                Instant.now().getEpochSecond(), newsId, actor);
    }

    public long countCallsSince(long epochSecond, String actor) {
        Long n = actor == null
                ? jdbc.queryForObject(
                        "SELECT COUNT(*) FROM analysis_call WHERE ts >= ?", Long.class, epochSecond)
                : jdbc.queryForObject(
                        "SELECT COUNT(*) FROM analysis_call WHERE ts >= ? AND actor = ?",
                        Long.class, epochSecond, actor);
        return n == null ? 0 : n;
    }

    public long countCallsSince(long epochSecond) {
        return countCallsSince(epochSecond, null);
    }

    public int pruneCalls(long beforeEpochSecond) {
        return jdbc.update("DELETE FROM analysis_call WHERE ts < ?", beforeEpochSecond);
    }

    public List<News> findByIds(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        return jdbc.query("SELECT * FROM news WHERE id IN (" + placeholders + ")", MAP, ids.toArray());
    }

    public int resetStuck() {
        return jdbc.update("UPDATE news SET analysis_status='pending' WHERE analysis_status='analyzing'");
    }

    public int releaseClaims(List<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        // 只回滚仍然是 analyzing 的：万一某条已经被处理成 done，不能被这里覆盖成 pending
        return jdbc.update(
                "UPDATE news SET analysis_status='pending' WHERE analysis_status='analyzing' AND id IN (" + placeholders + ")",
                ids.toArray());
    }

    public void saveAnalysis(long id, String json, String model) {
        jdbc.update("UPDATE news SET analysis_status='done', analysis_json=?, analyzed_at=?, model=? WHERE id=?",
                json, Instant.now().getEpochSecond(), model, id);
    }

    public void markFailed(long id) {
        jdbc.update("UPDATE news SET analysis_status='failed' WHERE id = ?", id);
    }

    public int requeueFailed() {
        return jdbc.update("UPDATE news SET analysis_status='pending' WHERE analysis_status='failed'");
    }

    public record Doc(long id, String title, String content) {
    }

    public List<Doc> findPendingEmbedding(String version, int limit, long now) {
        // 最新优先：回填一万条时，先让「今天的问题」能命中，历史慢慢补
        return jdbc.query("""
                SELECT id, title, content FROM news
                 WHERE (embedding_version IS NULL OR embedding_version <> ?)
                   AND id NOT IN (SELECT news_id FROM news_embedding_fail
                                   WHERE index_version = ? AND next_retry_at > ?)
                 ORDER BY id DESC
                 LIMIT ?
                """,
                (rs, i) -> new Doc(rs.getLong("id"), rs.getString("title"), rs.getString("content")),
                version, version, now, limit);
    }

    public void saveEmbedding(long id, String version, byte[] vec, int docChars, long now) {
        jdbc.update("""
                INSERT OR REPLACE INTO news_embedding (news_id, index_version, vec, doc_chars, updated_at)
                VALUES (?,?,?,?,?)
                """, id, version, vec, docChars, now);
        jdbc.update("UPDATE news SET embedding_version = ? WHERE id = ?", version, id);
        // 之前失败过、这次成功了，把失败记录清掉，否则它会一直占着退避名单
        jdbc.update("DELETE FROM news_embedding_fail WHERE news_id = ? AND index_version = ?", id, version);
    }

    public void markEmbeddedOnly(long id, String version) {
        // 标题和正文都空：没有可检索的内容，记成已索引，免得每轮都被当成待办捞出来
        jdbc.update("UPDATE news SET embedding_version = ? WHERE id = ?", version, id);
    }

    public int embeddingAttempts(long id, String version) {
        // 不能用 queryForObject：没有失败记录时它抛空结果异常而不是返回 null
        List<Integer> rows = jdbc.queryForList(
                "SELECT attempts FROM news_embedding_fail WHERE news_id = ? AND index_version = ?",
                Integer.class, id, version);
        return rows.isEmpty() ? 0 : rows.get(0);
    }

    public void recordEmbeddingFailure(long id, String version, String error, long nextRetryAt) {
        jdbc.update("""
                INSERT INTO news_embedding_fail (news_id, index_version, attempts, last_error, next_retry_at)
                VALUES (?,?,1,?,?)
                ON CONFLICT(news_id, index_version) DO UPDATE SET
                    attempts      = news_embedding_fail.attempts + 1,
                    last_error    = excluded.last_error,
                    next_retry_at = excluded.next_retry_at
                """, id, version, error, nextRetryAt);
    }

    public List<Long> searchIds(List<String> terms, long fromTs, long toTs, int limit) {
        if (terms == null || terms.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("SELECT id FROM news WHERE 1=1");
        for (int i = 0; i < terms.size(); i++) {
            sql.append(" AND (title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\')");
        }
        sql.append(" AND publish_time >= ? AND publish_time < ? ORDER BY publish_time DESC, id DESC LIMIT ?");

        List<Object> args = new ArrayList<>(terms.size() * 2 + 3);
        for (String t : terms) {
            args.add(t);
            args.add(t);
        }
        args.add(fromTs);
        args.add(toTs);
        args.add(limit);
        return jdbc.queryForList(sql.toString(), Long.class, args.toArray());
    }

    public long countEmbedded(String version) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM news WHERE embedding_version = ?", Long.class, version);
        return n == null ? 0 : n;
    }

    public long countPendingEmbedding(String version, long now) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM news
                 WHERE (embedding_version IS NULL OR embedding_version <> ?)
                   AND id NOT IN (SELECT news_id FROM news_embedding_fail
                                   WHERE index_version = ? AND next_retry_at > ?)
                """, Long.class, version, version, now);
        return n == null ? 0 : n;
    }

    public long countEmbeddingFailures(String version, long now) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM news_embedding_fail
                 WHERE index_version = ? AND next_retry_at > ?
                """, Long.class, version, now);
        return n == null ? 0 : n;
    }

    public Long lastEmbeddedAt(String version) {
        return jdbc.queryForObject(
                "SELECT MAX(updated_at) FROM news_embedding WHERE index_version = ?", Long.class, version);
    }

    private static News map(ResultSet rs, int rowNum) throws SQLException {
        long at = rs.getLong("analyzed_at");
        Long analyzedAt = rs.wasNull() ? null : at;
        return new News(
                rs.getLong("id"),
                rs.getString("item_id"),
                rs.getString("title"),
                rs.getString("content"),
                rs.getString("url"),
                rs.getLong("publish_time"),
                rs.getString("level"),
                rs.getString("stocks_json"),
                rs.getLong("created_at"),
                rs.getString("analysis_status"),
                rs.getString("analysis_json"),
                analyzedAt,
                rs.getString("model"));
    }
}
