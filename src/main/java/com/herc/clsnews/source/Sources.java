package com.herc.clsnews.source;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.config.BeanChoice;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 来源装配点：{@code app.source} 写哪个 id，就装配哪个实现。
 *
 * <p>两个来源都常驻容器（不再按配置挑 Bean），选谁只在这里发生一次：
 * 装配结果、可选清单都打一行日志，排查「为什么抓到的是假数据」时先看这行。
 */
@Component
@Slf4j
public class Sources {

    private final NewsSource current;
    private final Map<String, NewsSource> byId;

    public Sources(List<NewsSource> candidates, AppProps props) {
        this.byId = BeanChoice.indexById("新闻来源", candidates, NewsSource::id);
        this.current = BeanChoice.pick("新闻来源", "app.source", byId, props.getSource(), ClsApiSource.ID);
        log.info("新闻来源 app.source={} → {}（可用：{}）",
                current.id(), current.label(), catalog());
    }

    public NewsSource current() {
        return current;
    }

    private String catalog() {
        return byId.values().stream()
                .map(s -> s.id() + "=" + s.label())
                .collect(Collectors.joining("、"));
    }
}
