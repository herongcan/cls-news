package com.herc.clsnews.ai;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.model.News;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 分析实现的装配：{@code app.analysis.provider} 只认实现自己声明的 id。
 *
 * <p>关键约定是「装配」与「就绪」分开：配置选中的实现即使缺 key 也照常装配
 * （采集不受影响，点分析时由 {@code AnalysisService} 回 503），
 * 不能因为运行时不可用就把启动搞失败 —— 那会让一个能采集的服务起不来。
 */
class AnalyzersTest {

    private static Analyzer analyzer(String id, boolean requiresKey, boolean ready) {
        return new Analyzer() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String modelName() {
                return id + "-model";
            }

            @Override
            public boolean requiresKey() {
                return requiresKey;
            }

            @Override
            public boolean ready() {
                return ready;
            }

            @Override
            public AnalysisResult analyze(News news) {
                throw new UnsupportedOperationException("装配用例不该真的调模型");
            }
        };
    }

    private static AppProps withProvider(String value) {
        AppProps props = new AppProps();
        props.getAnalysis().setProvider(value);
        return props;
    }

    @Test
    @DisplayName("按 id 选中实现；留空走 stub，非法值启动失败并列出可用项")
    void selectsById() {
        List<Analyzer> all = List.of(analyzer("deepseek", true, false), analyzer("stub", false, true));

        assertThat(new Analyzers(all, withProvider("deepseek")).current().id()).isEqualTo("deepseek");
        assertThat(new Analyzers(all, withProvider(null)).current().id()).isEqualTo("stub");

        assertThatThrownBy(() -> new Analyzers(all, withProvider("deepsek")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.analysis.provider=deepsek")
                .hasMessageContaining("deepseek、stub");
    }

    @Test
    @DisplayName("缺 key 不影响装配：采集照常，分析在调用处按 NOT_READY 拒绝")
    void notReadyStillWired() {
        Analyzer deepseek = analyzer("deepseek", true, false);

        Analyzers analyzers = new Analyzers(List.of(deepseek), withProvider("deepseek"));

        assertThat(analyzers.current()).isSameAs(deepseek);
        assertThat(analyzers.current().ready()).isFalse();
    }

    @Test
    @DisplayName("重复 id 启动失败：否则被覆盖的那个永远选不到")
    void duplicateIdFailsFast() {
        assertThatThrownBy(() -> new Analyzers(
                List.of(analyzer("deepseek", true, true), analyzer("deepseek", true, true)),
                withProvider("deepseek")))
                .hasMessageContaining("id 重复 deepseek");
    }
}
