package com.herc.clsnews.job;

import com.herc.clsnews.store.NewsStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Clock;

/**
 * 启动后的一次性维护：把上次进程留下的 {@code analyzing} 捡回 {@code pending}，
 * 清掉过期的大模型调用记录。
 *
 * <p>两件事以前都写在 {@code AnalysisService} 的构造函数里 —— 那个类的职责是「处理一次点击」，
 * 却因为「反正启动时会 new 一个」而顺手动了库：副作用藏在构造里，测试每 new 一次就动一次数据，
 * 而「这是启动期的事」只能靠读代码猜出来。
 *
 * <p>为什么必须做：进程被杀时正在分析的那几条会永远停在 {@code analyzing}，
 * 既不成功也不会被重试，页面上表现为「一直转圈」；而 {@code resetStuck} 是它们唯一的出口。
 */
@Component
@Slf4j
public class AnalysisHousekeeping {

    /** 调用记录只为算「今日用了多少」，留 7 天足够排查一次异常消费，再长就是纯垃圾。 */
    static final int CALL_RETENTION_DAYS = 7;

    private final NewsStore store;
    private final Clock clock;

    public AnalysisHousekeeping(NewsStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        run();
    }

    /** 公开是为了能在测试里直接调：ApplicationReadyEvent 不会在纯单测里触发。 */
    public void run() {
        int stuck = store.resetStuck();
        if (stuck > 0) {
            log.warn("发现 {} 条上次未完成的分析，状态已复位，可重新点击分析", stuck);
        }
        int pruned = store.pruneCalls(clock.millis() / 1000 - (long) CALL_RETENTION_DAYS * 86400);
        if (pruned > 0) {
            log.info("清理 {} 条过期的大模型调用记录", pruned);
        }
    }
}
