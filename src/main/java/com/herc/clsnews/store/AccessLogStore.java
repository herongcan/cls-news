package com.herc.clsnews.store;

import com.herc.clsnews.web.UserAgent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Repository
public class AccessLogStore {

    private static final int UA_MAX = 512;
    private static final int PATH_MAX = 256;
    private static final int REFERER_MAX = 256;

    private static final long DEDUP_SECONDS = 60;

    private static final int SEEN_MAX = 4096;

    private final JdbcTemplate jdbc;

    private final Clock clock;

    private final Map<String, Long> lastSeen = new ConcurrentHashMap<>();

    public AccessLogStore(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public boolean record(String ip, String vid, String ua, String path, String referer) {
        String safeIp = ip == null ? "" : ip.trim();
        if (safeIp.isEmpty()) {
            return false;
        }
        long now = Instant.now().getEpochSecond();

        Long prev = lastSeen.get(safeIp);
        if (prev != null && now - prev < DEDUP_SECONDS) {
            return false;
        }
        if (lastSeen.size() > SEEN_MAX) {
            lastSeen.clear();
        }
        lastSeen.put(safeIp, now);

        UserAgent.Info info = UserAgent.parse(ua);
        jdbc.update("""
                INSERT INTO access_log (ts, day, ip, vid, ua, device, os, browser, path, referer)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                now,
                java.time.LocalDate.now(clock).toString(),
                safeIp,
                cut(cleanVid(vid), 64),
                cut(ua, UA_MAX),
                info.device(),
                info.os(),
                info.browser(),
                cut(path, PATH_MAX),
                cut(referer, REFERER_MAX));
        return true;
    }

    public long uvOnDay(String day) {
        Long n = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT COALESCE(NULLIF(vid, ''), ip)) FROM access_log WHERE day = ?
                """, Long.class, day);
        return n == null ? 0 : n;
    }

    public List<Map<String, Object>> deviceStats(String day) {
        return jdbc.queryForList("""
                SELECT device, COUNT(*) AS n FROM access_log
                WHERE day = ? GROUP BY device ORDER BY n DESC
                """, day);
    }

    public List<Map<String, Object>> hourHistogram(String day) {
        Map<Integer, Long> counts = new java.util.HashMap<>();
        jdbc.query("""
                SELECT CAST(strftime('%H', ts, 'unixepoch', 'localtime') AS INTEGER) AS h,
                       COUNT(*) AS n
                FROM access_log WHERE day = ? GROUP BY h
                """, (RowCallbackHandler) rs -> counts.put(rs.getInt("h"), rs.getLong("n")), day);

        List<Map<String, Object>> out = new java.util.ArrayList<>(24);
        for (int h = 0; h < 24; h++) {
            out.add(Map.of("hour", h, "n", counts.getOrDefault(h, 0L)));
        }
        return out;
    }

    public record LogRow(long id, long ts, String ip, String vid, String device, String os,
                         String browser, String path, String referer, String ua) {
    }

    public List<LogRow> list(String day, String ipPrefix, String device, long before, int limit) {
        List<Object> args = new java.util.ArrayList<>();
        String where = whereClause(day, ipPrefix, device, before, args);
        args.add(limit);
        return jdbc.query("""
                SELECT id, ts, ip, vid, device, os, browser, path, referer, ua
                FROM access_log""" + where + " ORDER BY id DESC LIMIT ?",
                (rs, i) -> new LogRow(
                        rs.getLong("id"), rs.getLong("ts"), rs.getString("ip"), rs.getString("vid"),
                        rs.getString("device"), rs.getString("os"), rs.getString("browser"),
                        rs.getString("path"), rs.getString("referer"), rs.getString("ua")),
                args.toArray());
    }

    public long countBy(String day, String ipPrefix, String device) {
        List<Object> args = new java.util.ArrayList<>();
        String where = whereClause(day, ipPrefix, device, 0, args);
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM access_log" + where, Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    private static String whereClause(String day, String ipPrefix, String device,
                                      long before, List<Object> args) {
        StringBuilder sb = new StringBuilder(" WHERE day = ?");
        args.add(day);
        if (ipPrefix != null && !ipPrefix.isBlank()) {
            sb.append(" AND ip LIKE ? ESCAPE '\\'");
            args.add(escapeLike(ipPrefix.trim()) + "%");
        }
        if (device != null && !device.isBlank()) {
            sb.append(" AND device = ?");
            args.add(device.trim());
        }
        if (before > 0) {
            sb.append(" AND id < ?");
            args.add(before);
        }
        return sb.toString();
    }

    private static String escapeLike(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    public long count() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM access_log", Long.class);
        return n == null ? 0 : n;
    }

    public int purgeBefore(long cutoffTs) {
        return jdbc.update("DELETE FROM access_log WHERE ts < ?", cutoffTs);
    }

    public static String cleanVid(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.length() < 8 || s.length() > 64) {
            return null;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F') || c == '-';
            if (!ok) {
                return null;
            }
        }
        return s;
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}
