package com.herc.clsnews.support;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;

/**
 * 测试用时间源。
 *
 * <p>业务代码只认注入的 {@link Clock}，测试就必须显式给一个 —— 这正是这次改造的目的：
 * 「今天是哪天」不再取决于跑测试那台机器的系统时区。
 */
public final class TestClock {

    /** 业务时区，与 {@code app.timezone} 的默认值一致。 */
    public static final ZoneId CST = ZoneId.of("Asia/Shanghai");

    private TestClock() {
    }

    /** 北京时间，时间照常走。默认用它，除非要断言跨日边界。 */
    public static Clock cst() {
        return Clock.system(CST);
    }

    /** 钉在某一刻，用来断言「日切发生在北京时间 0 点」这类边界。 */
    public static Clock at(String isoInstant) {
        return Clock.fixed(Instant.parse(isoInstant), CST);
    }
}
