package com.herc.clsnews.job;

import com.herc.clsnews.store.AccessLogStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

@Component
public class AccessLogCleaner {

    private static final Logger log = LoggerFactory.getLogger(AccessLogCleaner.class);

    private static final int KEEP_DAYS = 90;

    private final AccessLogStore access;

    public AccessLogCleaner(AccessLogStore access) {
        this.access = access;
    }

    @Scheduled(cron = "0 40 4 * * *")
    public void purge() {
        long cutoff = Instant.now().getEpochSecond() - (long) KEEP_DAYS * 86400;
        try {
            int n = access.purgeBefore(cutoff);
            if (n > 0) {
                log.info("access_log 清理 {} 行（保留 {} 天）", n, KEEP_DAYS);
            }
        } catch (Exception e) {
            // 清理失败不影响任何业务，下一轮再试即可
            log.warn("access_log 清理失败：{}", e.getMessage());
        }
    }
}
