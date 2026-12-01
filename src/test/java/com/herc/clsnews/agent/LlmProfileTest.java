package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.herc.clsnews.ai.LlmKey;
import com.herc.clsnews.config.AppProps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「留空则继承 analysis」这条规则以前只写在 application.yml 的注释里，代码里两个客户端各抄一份。
 * 这几条用例把它钉住：改坏了就是「分析能用、问答 401」。
 */
class LlmProfileTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String ANALYSIS_BASE = "https://analysis.example.com/v1";

    @TempDir
    Path home;

    private String originalHome;

    /** 隔离 ~/.codex/auth.json：不隔离的话本机有没有配 key 会改变用例结果。 */
    private void useFakeHome() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
    }

    @AfterEach
    void restoreHome() {
        if (originalHome != null) {
            System.setProperty("user.home", originalHome);
        }
    }

    private LlmProfile profile(AppProps props) {
        return new LlmProfile(props, new LlmKey(props, MAPPER));
    }

    private static AppProps base() {
        AppProps p = new AppProps();
        p.getAnalysis().setApiKey("sk-analysis-0123456789");
        p.getAnalysis().setBaseUrl(ANALYSIS_BASE);
        p.getAnalysis().setModel("analysis-model");
        return p;
    }

    @Test
    @DisplayName("agent 的 model/base-url 留空：继承 analysis")
    void blankAgentInheritsAnalysis() {
        useFakeHome();
        AppProps p = base();
        p.getAgent().setModel("");
        p.getAgent().setBaseUrl("");

        LlmProfile prof = profile(p);

        assertThat(prof.model()).isEqualTo("analysis-model");
        assertThat(prof.baseUrl()).isEqualTo(ANALYSIS_BASE);
    }

    @Test
    @DisplayName("agent 自己配了就用 agent 的，不被 analysis 覆盖")
    void agentOverridesAnalysis() {
        useFakeHome();
        AppProps p = base();
        p.getAgent().setModel("agent-model");
        p.getAgent().setBaseUrl("https://agent.example.com/v1");

        LlmProfile prof = profile(p);

        assertThat(prof.model()).isEqualTo("agent-model");
        assertThat(prof.baseUrl()).isEqualTo("https://agent.example.com/v1");
    }

    @Test
    @DisplayName("两边都留空：落到内置默认值，不是空串")
    void bothBlankFallsBackToDefaults() {
        useFakeHome();
        AppProps p = base();
        p.getAnalysis().setModel("");
        p.getAnalysis().setBaseUrl("");
        p.getAgent().setModel("");
        p.getAgent().setBaseUrl("");

        LlmProfile prof = profile(p);

        assertThat(prof.model()).isEqualTo(LlmProfile.DEFAULT_MODEL);
        assertThat(prof.baseUrl()).isEqualTo(LlmProfile.DEFAULT_BASE_URL);
    }

    @Test
    @DisplayName("key 全站一份：ready() 反映的是「能不能发请求」，不是「配了没有」")
    void keyComesFromAnalysis() {
        useFakeHome();
        LlmProfile prof = profile(base());

        assertThat(prof.ready()).isTrue();
        assertThat(prof.apiKey()).isEqualTo("sk-analysis-0123456789");
    }

    @Test
    @DisplayName("没有 key 时 ready()=false、apiKey=null，调用方据此降级而不是发空凭证")
    void noKeyIsNotReady() {
        useFakeHome();
        AppProps p = base();
        p.getAnalysis().setApiKey("");

        LlmProfile prof = profile(p);

        assertThat(prof.ready()).isFalse();
        assertThat(prof.apiKey()).isNull();
    }

    @Test
    @DisplayName("caps 与采样参数仍取 agent 那组：连接继承，能力不继承")
    void capsAndSamplingStayOnAgent() {
        useFakeHome();
        AppProps p = base();
        p.getAgent().setProvider("relay");
        p.getAgent().setSupportsTools(false);
        p.getAgent().setTemperature(0.7);
        p.getAgent().setMaxTokensOut(1234);

        LlmProfile prof = profile(p);

        assertThat(prof.caps().provider()).isEqualTo("relay");
        assertThat(prof.caps().canResearch()).isFalse();
        assertThat(prof.temperature()).isEqualTo(0.7);
        assertThat(prof.maxTokensOut()).isEqualTo(1234);
    }
}
