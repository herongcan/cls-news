package com.herc.clsnews.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 装配规则的契约：这三种错都必须**在启动期**炸，而且报错要能直接告诉人怎么改。
 *
 * <p>改造前的形态是「配置写错 → 容器里没有 Bean → NoSuchBeanDefinitionException」，
 * 报错里既没有可选值、也看不出是拼写问题。这里的断言就是防止退回那种形态。
 */
class BeanChoiceTest {

    private record Impl(String id) {
    }

    private static final Function<Impl, String> ID = Impl::id;

    @Test
    @DisplayName("配置留空走缺省实现，前后空格忽略")
    void blankFallsBack() {
        Map<String, Impl> byId = BeanChoice.indexById("t", List.of(new Impl("a"), new Impl("b")), ID);

        assertThat(BeanChoice.pick("t", "app.x", byId, null, "a").id()).isEqualTo("a");
        assertThat(BeanChoice.pick("t", "app.x", byId, "   ", "a").id()).isEqualTo("a");
        assertThat(BeanChoice.pick("t", "app.x", byId, " b ", "a").id()).isEqualTo("b");
    }

    @Test
    @DisplayName("未知取值：报错带配置名、写错的值和可用清单")
    void unknownValueListsCandidates() {
        Map<String, Impl> byId = BeanChoice.indexById("t", List.of(new Impl("cls-api"), new Impl("mock")), ID);

        assertThatThrownBy(() -> BeanChoice.pick("t", "app.source", byId, "mokk", "cls-api"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.source=mokk")
                .hasMessageContaining("cls-api、mock");
    }

    @Test
    @DisplayName("id 重复：静默覆盖会让其中一个实现永远选不到")
    void duplicateIdFailsFast() {
        assertThatThrownBy(() -> BeanChoice.indexById("t", List.of(new Impl("a"), new Impl("a")), ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("id 重复 a");
    }

    @Test
    @DisplayName("实现没声明 id、或一个实现都没有，也要说清楚")
    void malformedCandidates() {
        assertThatThrownBy(() -> BeanChoice.indexById("t", List.of(new Impl(" ")), ID))
                .hasMessageContaining("未声明 id");
        assertThatThrownBy(() -> BeanChoice.indexById("t", List.of(), ID))
                .hasMessageContaining("没有任何实现注册");
    }

    @Test
    @DisplayName("索引保持注入顺序，日志里的可用清单才和 @Order 一致")
    void keepsOrder() {
        Map<String, Impl> byId = BeanChoice.indexById("t",
                List.of(new Impl("b"), new Impl("a"), new Impl("c")), ID);

        assertThat(byId.keySet()).containsExactly("b", "a", "c");
    }
}
