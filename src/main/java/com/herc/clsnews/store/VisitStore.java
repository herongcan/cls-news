package com.herc.clsnews.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

@Repository
public class VisitStore {

    private static final Logger log = LoggerFactory.getLogger(VisitStore.class);

    private static final int IP_MAX_LEN = 64;

    private static final String KEY_VID = "v:";
    private static final String KEY_IP = "ip:";

    private final JdbcTemplate jdbc;

    public VisitStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void migrateLegacyVisit() {
        try {
            String today = LocalDate.now(ZoneId.systemDefault()).toString();
            int n = jdbc.update("""
                    INSERT OR IGNORE INTO visitor (k, day, ip, vid, first_ts, last_ts, hits)
                    SELECT 'ip:' || ip, day, ip, NULL, first_ts, last_ts, hits
                    FROM visit WHERE day < ?
                    """, today);
            if (n > 0) {
                log.info("访客表迁移：{} 行旧 IP 口径数据并入 visitor", n);
            }
        } catch (Exception e) {
            log.warn("访客表迁移失败（不影响启动，累计从今天重新算）：{}", e.getMessage());
        }
    }

    public void record(String ip, String vid, String day) {
        String safeIp = normalize(ip);
        if (safeIp == null) {
            return;
        }
        // vid 已在 Controller 里清洗过（只允许十六进制与连字符）。这里再判一次空：
        // 否则 k 会变成裸的 "v:"，所有拿不到 vid 的人会被并成同一个访客
        String key = (vid != null && !vid.isEmpty()) ? KEY_VID + vid : KEY_IP + safeIp;
        long now = Instant.now().getEpochSecond();
        jdbc.update("""
                INSERT INTO visitor (k, day, ip, vid, first_ts, last_ts, hits)
                VALUES (?, ?, ?, ?, ?, ?, 1)
                ON CONFLICT(k, day) DO UPDATE SET
                    last_ts = excluded.last_ts,
                    ip      = excluded.ip,
                    hits    = visitor.hits + 1
                """, key, day, safeIp, vid, now, now);
    }

    public long countToday(String day) {
        // 主键已保证 k+day 唯一，COUNT(*) 就等于「不同设备数」；
        // 写成 DISTINCT 是为了让 SQL 自解释，也跟旧实现保持同一副长相
        Long n = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT k) FROM visitor WHERE day = ?", Long.class, day);
        return n == null ? 0 : n;
    }

    public long countTotal() {
        Long n = jdbc.queryForObject("SELECT COUNT(DISTINCT k) FROM visitor", Long.class);
        return n == null ? 0 : n;
    }

    public long hitsToday(String day) {
        Long n = jdbc.queryForObject(
                "SELECT COALESCE(SUM(hits), 0) FROM visitor WHERE day = ?", Long.class, day);
        return n == null ? 0 : n;
    }

    public List<Map<String, Object>> recentDays(int limit) {
        int n = Math.max(1, Math.min(limit, 90));
        return jdbc.queryForList("""
                SELECT day, COUNT(DISTINCT k) AS uv, SUM(hits) AS pv
                FROM visitor GROUP BY day ORDER BY day DESC LIMIT ?
                """, n);
    }

    private static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.length() > IP_MAX_LEN) {
            return null;
        }
        boolean hasSeparator = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '.' || c == ':') {
                hasSeparator = true;
                continue;
            }
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || c == '_' || c == '-';
            if (!ok) {
                return null;
            }
        }
        // 至少得有个 . 或 :，否则 "abc" 这种也会被当成一个访客
        return hasSeparator ? s : null;
    }
}
