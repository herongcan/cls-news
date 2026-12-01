package com.herc.clsnews.ai;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.config.BeanChoice;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 分析实现装配点：{@code app.analysis.provider} 写哪个 id，就装配哪个实现。
 *
 * <p>和 {@code Sources} 同一套规则：实现全部常驻容器（不再按配置挑 Bean），选择只在这里发生。
 * 与来源不同的是它有「能力」要播报：是否需要 key、现在是否就绪 —— 两个链路的
 * {@code ready()}/{@code usage()} 最终都落在这一个实例上。
 *
 * <p>装配结果在构造期固定：配置不热更新，运行期再按配置查一次只会多一条分支。
 */
@Component
@Slf4j
public class Analyzers {

    private final Analyzer current;

    private final Map<String, Analyzer> byId;

    public Analyzers(List<Analyzer> candidates, AppProps props) {
        this.byId = BeanChoice.indexById("分析实现", candidates, Analyzer::id);
        this.current = BeanChoice.pick("分析实现", "app.analysis.provider", byId,
                props.getAnalysis().getProvider(), StubAnalyzer.ID);
        announce(props.getAnalysis().isEnabled());
    }

    public Analyzer current() {
        return current;
    }

    /**
     * 启动期说清三件事：选了谁、能不能用、还有哪些可选。
     *
     * <p>「缺 key」的 ERROR 只由 {@code LlmKey} 打一次（它知道三个取 key 的途径和排查提示），
     * 这里降成 WARN 只报装配结论并指回那一行 —— 两处都打 ERROR 会让人以为有两个独立故障。
     * 分析关着时连 WARN 都不该有；不需要 key 的占位实现更不该。
     */
    private void announce(boolean enabled) {
        String catalog = byId.values().stream()
                .map(a -> a.id() + "=" + a.modelName())
                .collect(Collectors.joining("、"));
        if (!enabled) {
            log.info("分析已关闭（app.analysis.enabled=false）：装配 {}（{}），可用：{}",
                    current.id(), current.describe(), catalog);
        } else if (current.requiresKey() && !current.ready()) {
            log.warn("app.analysis.provider={} 已装配但当前不可用，单条分析与后台分析都会停在「未就绪」"
                    + "（缺 key 的原因见上面「模型 key」那行）：{}。可用：{}",
                    current.id(), current.describe(), catalog);
        } else {
            log.info("分析实现 app.analysis.provider={} → {}（可用：{}）", current.id(), current.describe(), catalog);
        }
    }
}
