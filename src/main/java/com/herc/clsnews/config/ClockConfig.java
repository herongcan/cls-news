package com.herc.clsnews.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.ZoneId;

/**
 * 全站唯一的时间源。
 *
 * <p>为什么不是各处直接 {@code LocalDate.now()}：日切口径分散在配额、访客统计、日志筛选、
 * 时间展示里，只要有一处用了 {@code systemDefault()}，服务器在 UTC 上就会出现
 * 「同一个自然日，两个接口算出不同的今天」。注入 {@link Clock} 之后：
 * <ul>
 *   <li>时区只有一个定义（{@code app.timezone}），改一处全站生效</li>
 *   <li>测试可以塞 {@code Clock.fixed(...)} 断言跨日边界，不必等 0 点</li>
 * </ul>
 *
 * <p>注意：{@code System.currentTimeMillis()} 仍用于「耗时/过期」这类时长判断 ——
 * 那里与日历无关，换成 Clock 只是多一层间接。要换的是「哪一天」。
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock appClock(AppProps props) {
        // 时区写错就直接启动失败：静默退回 systemDefault 会让上面说的那个 bug 悄悄回来
        ZoneId zone = ZoneId.of(props.getTimezone());
        return Clock.system(zone);
    }
}
