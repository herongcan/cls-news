package com.herc.clsnews.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 探针响应的判定规则。
 *
 * <p><b>这里最容易错的一条</b>：HTTP 200 但模型没调工具，该记 {@code null}（无法确认），
 * 不是 {@code false}（不支持）。记成 false 会让「明明能用、只是模型不听话」的渠道被判死，
 * 而人看到 false 只会去换渠道 —— 换完还是一样，因为问题从来不在渠道。
 */
class ProviderProbeTest {

    private static final String TOOL_CALL_BODY = """
            {"choices":[{"message":{"role":"assistant","content":null,
              "tool_calls":[{"id":"call_1","type":"function",
                "function":{"name":"echo","arguments":"{\\"text\\":\\"ping\\"}"}}]}}],
             "usage":{"prompt_tokens":80,"completion_tokens":20}}""";

    private static final String PLAIN_ANSWER_BODY = """
            {"choices":[{"message":{"role":"assistant","content":"你好，我不需要调用工具。"}}],
             "usage":{"prompt_tokens":80,"completion_tokens":12}}""";

    @Test
    @DisplayName("模型回了 tool_calls ⇒ 支持，置信")
    void toolCallsMeansSupported() {
        ProviderProbe p = DeepSeekResearchLlm.interpret(200, TOOL_CALL_BODY, 820, "deepseek-flash");
        assertTrue(p.ok());
        assertEquals(Boolean.TRUE, p.toolsSupported());
        assertEquals(820, p.latencyMs());
        assertEquals("deepseek-flash", p.model());
        assertThat(p.note()).contains("tool_calls");
    }

    @Test
    @DisplayName("200 但没调工具 ⇒ 无法确认（null），不是不支持")
    void plainAnswerIsUnknownNotFalse() {
        ProviderProbe p = DeepSeekResearchLlm.interpret(200, PLAIN_ANSWER_BODY, 640, "m");
        assertTrue(p.ok(), "探针本身跑通了");
        assertNull(p.toolsSupported(), "不能因为模型不听话就判渠道不支持");
        assertThat(p.note()).contains("无法确认");
    }

    @Test
    @DisplayName("400 且错误体提到 tools ⇒ 探针成功 + 结论「不支持」")
    void rejectedToolsIsAConclusionNotAFailure() {
        String body = "{\"error\":{\"message\":\"Unrecognized request argument supplied: tools\"}}";
        ProviderProbe p = DeepSeekResearchLlm.interpret(400, body, 300, "relay");
        assertTrue(p.ok(), "请求发出去了、也被理解了，只是没这个能力 —— 这正是要的答案");
        assertEquals(Boolean.FALSE, p.toolsSupported());
        assertThat(p.note()).contains("HTTP 400");
    }

    @Test
    @DisplayName("401 鉴权失败 ⇒ 探针失败，不能算「不支持 tools」")
    void authFailureIsProbeFailure() {
        ProviderProbe p = DeepSeekResearchLlm.interpret(401,
                "{\"error\":{\"message\":\"Invalid API key\"}}", 120, "m");
        assertFalse(p.ok());
        assertNull(p.toolsSupported());
        assertThat(p.note()).contains("401");
    }

    @Test
    @DisplayName("200 但响应不是 JSON ⇒ 探针失败（多半是打到了 HTML 网关）")
    void htmlBodyIsFailure() {
        ProviderProbe p = DeepSeekResearchLlm.interpret(200, "<html>gateway</html>", 90, "m");
        assertFalse(p.ok());
        assertThat(p.note()).contains("JSON");
    }

    @Test
    @DisplayName("没探过 ≠ 探失败：两个状态必须分开")
    void neverIsDistinctFromFailed() {
        ProviderProbe never = ProviderProbe.never();
        ProviderProbe failed = ProviderProbe.failed("m", 100, "连不上");
        assertFalse(never.ok());
        assertEquals(0, never.at(), "没探过没有时间戳");
        assertThat(never.note()).contains("还没探测过");
        assertFalse(failed.ok());
        assertThat(failed.at()).isGreaterThan(0);
        assertThat(failed.note()).contains("连不上");
    }
}
