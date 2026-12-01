package com.herc.clsnews.source;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.RawItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 来源装配：{@code app.source} 只认实现自己声明的 id，写错在启动期就报出来。
 *
 * <p>以前 mock 与 cls-api 各挂一条 {@code @ConditionalOnProperty}，第三个来源要再抄一条；
 * 写错名字则两个 Bean 都不存在，报的是「找不到 NewsSource」。
 */
class SourcesTest {

    private static NewsSource source(String id, String label) {
        return new NewsSource() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String label() {
                return label;
            }

            @Override
            public List<RawItem> fetch() {
                return List.of();
            }
        };
    }

    private static AppProps withSource(String value) {
        AppProps props = new AppProps();
        props.setSource(value);
        return props;
    }

    @Test
    @DisplayName("按 id 选中对应实现，留空走 cls-api")
    void selectsById() {
        List<NewsSource> all = List.of(source("cls-api", "真实"), source("mock", "假数据"));

        assertThat(new Sources(all, withSource("mock")).current().id()).isEqualTo("mock");
        assertThat(new Sources(all, withSource(null)).current().id()).isEqualTo("cls-api");
        assertThat(new Sources(all, withSource("")).current().id()).isEqualTo("cls-api");
    }

    @Test
    @DisplayName("id 与展示名分开：配置用短标识，页面拿 label")
    void idAndLabelAreSeparate() {
        Sources sources = new Sources(List.of(source("mock", "mock (假数据)")), withSource("mock"));

        assertThat(sources.current().id()).isEqualTo("mock");
        assertThat(sources.current().label()).isEqualTo("mock (假数据)");
    }

    @Test
    @DisplayName("未知来源：启动失败并列出可用值，而不是等到抓取时才空指针")
    void unknownSourceFailsFast() {
        assertThatThrownBy(() -> new Sources(List.of(source("cls-api", "真实"), source("mock", "假")),
                withSource("cls")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.source=cls")
                .hasMessageContaining("cls-api、mock");
    }
}
