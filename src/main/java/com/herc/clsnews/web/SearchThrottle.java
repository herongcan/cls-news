package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;

@Component
public class SearchThrottle {

    private static final Logger log = LoggerFactory.getLogger(SearchThrottle.class);

    public record Decision(boolean allowed, long retryAfterSec) {
        static final Decision OK = new Decision(true, 0);
    }

    private static final class Window {
        long minute;
        int count;
    }

    private final Map<String, Window> perKey = new HashMap<>();
    private final int perMinute;
    private final int globalPerMinute;
    private final LongSupplier now;

    private long globalMinute;
    private int globalCount;
    private long lastSweep;

    @Autowired
    public SearchThrottle(AppProps props) {
        this(props, System::currentTimeMillis);
    }

    SearchThrottle(AppProps props, LongSupplier now) {
        AppProps.Rag cfg = props.getRag();
        this.now = now;
        // 0 表示不限：本地调试不想被自己的额度挡住
        this.perMinute = Math.max(0, cfg.getSearchPerMinute());
        this.globalPerMinute = Math.max(0, cfg.getSearchGlobalPerMinute());
        this.lastSweep = now.getAsLong();
        log.info("语义检索限次：每账号 {} 次/分钟，全局 {} 次/分钟（0=不限）", perMinute, globalPerMinute);
    }

    public synchronized Decision acquire(String user, String ip) {
        if (perMinute <= 0 && globalPerMinute <= 0) return Decision.OK;

        long t = now.getAsLong();
        long minute = t / 60_000;
        sweepIfDue(t, minute);
        // 固定窗口：报的是「下一个整分钟还有多久」，不是剩余额度用完的时间
        long retry = Math.max(1, 60 - (t % 60_000) / 1000);

        if (globalPerMinute > 0) {
            if (globalMinute != minute) {
                globalMinute = minute;
                globalCount = 0;
            }
            if (globalCount >= globalPerMinute) return new Decision(false, retry);
        }

        Window w = null;
        if (perMinute > 0) {
            w = perKey.computeIfAbsent(key(user, ip), k -> new Window());
            if (w.minute != minute) {
                w.minute = minute;
                w.count = 0;
            }
            // 先判后加：被个人额度拒掉的请求不该占掉全局的那一格
            if (w.count >= perMinute) return new Decision(false, retry);
        }

        if (globalPerMinute > 0) globalCount++;
        if (w != null) w.count++;
        return Decision.OK;
    }

    private void sweepIfDue(long t, long minute) {
        if (t - lastSweep < 60_000) return;
        lastSweep = t;
        perKey.entrySet().removeIf(e -> e.getValue().minute != minute);
    }

    private static String key(String user, String ip) {
        String u = user == null ? "" : user.trim();
        return u.isEmpty() ? "ip:" + (ip == null ? "" : ip) : "u:" + u;
    }

    int size() {
        return perKey.size();
    }
}
