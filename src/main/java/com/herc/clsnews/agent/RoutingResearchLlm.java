package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.herc.clsnews.config.AppProps;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Consumer;

@Primary
@Component
public class RoutingResearchLlm implements ResearchLlm {

    private static final Logger log = LoggerFactory.getLogger(RoutingResearchLlm.class);

    private final DeepSeekResearchLlm legacy;
    private final SpringAiResearchLlm modern;
    private final boolean modernActive;

    public RoutingResearchLlm(DeepSeekResearchLlm legacy, SpringAiResearchLlm modern, AppProps props) {
        this.legacy = legacy;
        this.modern = modern;
        String mode = props.getAgent().getModelClient();
        boolean asked = mode != null && "spring-ai".equalsIgnoreCase(mode.trim());
        this.modernActive = asked && modern.ready();

        if (asked && !modernActive) {
            log.warn("app.agent.model-client=spring-ai 但客户端未就绪（缺 key），本次仍走 legacy");
        } else if (modernActive) {
            log.warn("自由问答走 spring-ai 实现（model-client=spring-ai）；探针仍由 legacy 提供");
        } else {
            log.info("自由问答走 legacy 实现（model-client={}）", mode);
        }
    }

    private ResearchLlm pick() {
        return modernActive ? modern : legacy;
    }

    @Override
    public Turn chat(List<Message> messages, JsonNode tools) throws Exception {
        return pick().chat(messages, tools);
    }

    @Override
    public Turn chat(List<Message> messages, JsonNode tools, Consumer<String> onDelta) throws Exception {
        return pick().chat(messages, tools, onDelta);
    }

    @Override
    public boolean ready() {
        return modernActive ? modern.ready() : legacy.ready();
    }

    @Override
    public String modelName() {
        return pick().modelName();
    }

    @Override
    public String clientName() {
        return pick().clientName();
    }

    // 探针是裸 HTTP 请求，与客户端实现无关，只保留一份实现免得两边判定漂移
    @Override
    public ProviderProbe probeTools() {
        return legacy.probeTools();
    }

    @Override
    public ProviderProbe lastProbe() {
        return legacy.lastProbe();
    }
}
