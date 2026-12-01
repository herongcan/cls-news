package com.herc.clsnews.agent.tool;

import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestClock;
import com.herc.clsnews.support.TestViews;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 条件注册的行为测试。
 *
 * <p>这条比"注解还在不在"更有意义：它证明 {@code app.rag.search-enabled=false} 时
 * 这个工具**真的不在容器里** —— schema 少一项、循环调不到、提示词也不会介绍它。
 * 三处同步是靠"只有一个开关"做到的，不是靠三处各写一遍 if。
 */
class RelatedNewsToolConditionTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(NewsStore.class, () -> mock(NewsStore.class))
            .withBean(RagSearchService.class, () -> mock(RagSearchService.class))
            // 渲染器要 Clock（时间按业务时区格式化），这里直接给一个，不走 ClockConfig
            .withBean(NewsToolRenderer.class, () -> new NewsToolRenderer(TestClock.cst(), TestViews.factory()))
            .withUserConfiguration(Wiring.class);

    @Test
    @DisplayName("默认注册：检索开着时工具在容器里")
    void registeredByDefault() {
        runner.run(ctx -> assertThat(ctx).hasSingleBean(RelatedNewsTool.class));
    }

    @Test
    @DisplayName("关掉检索：工具 Bean 不存在")
    void absentWhenSearchDisabled() {
        runner.withPropertyValues("app.rag.search-enabled=false")
                .run(ctx -> assertThat(ctx).doesNotHaveBean(RelatedNewsTool.class));
    }

    @Configuration(proxyBeanMethods = false)
    @Import(RelatedNewsTool.class)
    static class Wiring {
    }
}
