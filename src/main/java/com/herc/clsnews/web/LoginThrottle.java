package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

@Component
@ConditionalOnProperty(prefix = "app.security", name = "enabled", havingValue = "true")
public class LoginThrottle {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);

    public record Decision(boolean allowed, long retryAfterSec) {
        static final Decision OK = new Decision(true, 0);
    }

    private static final class Entry {
        int fails;
        long lockUntil;
        long touchedAt;
    }

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    private final int maxFails;
    private final long lockMs;
    private final long failDelayMs;
    private final long maxDelayMs;
    private final LongSupplier now;
    private volatile long lastSweep;

    @Autowired
    public LoginThrottle(AppProps props) {
        this(props, System::currentTimeMillis);
    }

    LoginThrottle(AppProps props, LongSupplier now) {
        AppProps.Security cfg = props.getSecurity();
        this.now = now;
        this.maxFails = Math.max(1, cfg.getLoginMaxFails());
        this.lockMs = Math.max(0, millis(cfg.getLoginLock(), Duration.ofMinutes(15)));
        this.failDelayMs = Math.max(0, millis(cfg.getLoginFailDelay(), Duration.ofMillis(200)));
        this.maxDelayMs = Math.max(failDelayMs, millis(cfg.getLoginMaxDelay(), Duration.ofSeconds(2)));
        this.lastSweep = now.getAsLong();
        log.info("换令牌限流：{} 次失败锁 {}，失败延迟上限 {}ms",
                maxFails, Duration.ofMillis(lockMs), maxDelayMs);
    }

    private static long millis(Duration d, Duration fallback) {
        return (d == null ? fallback : d).toMillis();
    }

    public Decision check(String ip, String user) {
        long t = now.getAsLong();
        sweepIfDue(t);

        Entry e = entries.get(key(ip, user));
        if (e == null) return Decision.OK;

        synchronized (e) {
            if (e.lockUntil == 0) return Decision.OK;
            if (e.lockUntil > t) {
                return new Decision(false, Math.max(1, (e.lockUntil - t + 999) / 1000));
            }
            // 锁到期：清空重来
            e.lockUntil = 0;
            e.fails = 0;
            e.touchedAt = t;
            return Decision.OK;
        }
    }

    public long recordFailure(String ip, String user) {
        long t = now.getAsLong();
        String k = key(ip, user);

        Entry e = entries.computeIfAbsent(k, x -> new Entry());
        long delay;
        boolean locked = false;
        int fails;
        synchronized (e) {
            e.fails++;
            e.touchedAt = t;
            fails = e.fails;
            if (lockMs > 0 && e.fails >= maxFails && e.lockUntil <= t) {
                e.lockUntil = t + lockMs;
                locked = true;
            }
            delay = backoff(fails);
        }

        if (locked) {
            // 这一条是运维最需要的线索：突然出现大量「换令牌失败」，就是有人在试口令
            log.warn("换令牌连续失败 {} 次，锁定 {}s：ip={} user={}",
                    fails, lockMs / 1000, ip, user);
        }
        return delay;
    }

    public void recordSuccess(String ip, String user) {
        entries.remove(key(ip, user));
    }

    private long backoff(int fails) {
        if (failDelayMs <= 0) return 0;
        int shift = Math.min(fails - 1, 20);
        long d = failDelayMs << shift;
        return d <= 0 || d > maxDelayMs ? maxDelayMs : d;
    }

    private void sweepIfDue(long t) {
        if (t - lastSweep < 60_000) return;
        lastSweep = t;
        long staleBefore = t - Math.max(lockMs, 60_000);
        entries.entrySet().removeIf(en -> {
            Entry e = en.getValue();
            synchronized (e) {
                return e.lockUntil <= t && e.touchedAt < staleBefore;
            }
        });
    }

    private static String key(String ip, String user) {
        return (ip == null ? "" : ip) + '\u0000' + (user == null ? "" : user);
    }

    int size() {
        return entries.size();
    }
}
