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

    public List<News> before(long beforeId, int limit) {
        return jdbc.query(
                "SELECT * FROM news WHERE id < ? ORDER BY publish_time DESC, id DESC LIMIT ?", MAP, beforeId, limit);
    }

    public long countBefore(long beforeId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM news WHERE id < ?", Long.class, beforeId);
        return n == null ? 0 : n;
    }

    public List<News> search(String pattern, long beforeId, int limit) {
        return jdbc.query("""
                SELECT * FROM news
                 WHERE (title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\')
                   AND id < ?
                 ORDER BY publish_time DESC, id DESC
                 LIMIT ?
                """, MAP, pattern, pattern, beforeId, limit);
    }

    public long countSearch(String pattern) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(*) FROM news
                 WHERE title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\'
                """, Long.class, pattern, pattern);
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
