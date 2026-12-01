package com.herc.clsnews.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 轮次控制的判定表。
 *
 * <p>只测 {@link Rounds} 本身：入参是轮号、模型意图、正文是否为空、已空手几轮，
 * 出参是四种动作之一。端到端行为（开流、工具真实执行、落库）仍由
 * {@link AgentResearchServiceTest} 覆盖，这里不重复。
 */
class RoundsTest {

    @ParameterizedTest(name = "[{index}] 第{0}轮 要工具={1} 正文空={2} 已空手{3} → {4}")
    @CsvSource({
            // 允许带工具的轮次：要工具就执行工具，哪怕同时给了正文
            "0, true,  true,  0, CALL_TOOLS",
            "0, true,  false, 0, CALL_TOOLS",
            "1, true,  true,  0, CALL_TOOLS",
            "2, true,  true,  0, CALL_TOOLS",
            "2, true,  true,  1, CALL_TOOLS",

            // 允许带工具但不想要：正文就是答案，不查库
            "0, false, false, 0, ANSWER",
            "1, false, false, 0, ANSWER",
            "2, false, false, 1, ANSWER",

            // 收束轮（round >= MAX_TOOL_ROUNDS）：工具请求一律不认
            "3, true,  true,  0, STALL",
            "3, true,  false, 0, ANSWER",
            "4, true,  true,  0, STALL",

            // 收束轮正常作答
            "3, false, false, 0, ANSWER",
            "4, false, false, 0, ANSWER",

            // 空正文：还有一次机会
            "0, false, true,  0, STALL",
            "1, false, true,  0, STALL",
            "3, false, true,  0, STALL",
            "4, false, true,  0, STALL",

            // 空正文且此前已空手过一次：放弃（工具轮不清零，所以不一定是相邻两轮）
            "0, false, true,  1, GIVE_UP",
            "1, false, true,  1, GIVE_UP",
            "3, true,  true,  1, GIVE_UP",
            "4, false, true,  1, GIVE_UP",
    })
    void decideTable(int round, boolean wantsTools, boolean answerBlank, int stallsSoFar,
                     Rounds.Move expect) {
        assertEquals(expect, Rounds.decide(round, wantsTools, answerBlank, stallsSoFar));
    }

    @Test
    @DisplayName("工具请求与正文同时出现时，先认工具 —— 正文丢弃是既有语义")
    void toolsWinOverContent() {
        // 这条单拎出来，是因为它不像「对不对」而像「要不要」：
        // 模型有时会先说一句「我查一下」再给 tool_calls，那句不该被当成最终答案
        assertThat(Rounds.decide(1, true, false, 0)).isEqualTo(Rounds.Move.CALL_TOOLS);
    }

    @Test
    @DisplayName("轮号边界：0..2 可带工具，第 3 轮起一律收束（超界也算）")
    void roundBoundaries() {
        assertFalse(Rounds.isFinal(0));
        assertFalse(Rounds.isFinal(Rounds.MAX_TOOL_ROUNDS - 1));
        assertTrue(Rounds.isFinal(Rounds.MAX_TOOL_ROUNDS));
        // 超界仍算收束：循环要是哪天被写成 round <= MAX + 1，最后那轮也不能带工具
        assertTrue(Rounds.isFinal(Rounds.MAX_TOOL_ROUNDS + 1));

        assertTrue(Rounds.offersTools(0));
        assertTrue(Rounds.offersTools(Rounds.MAX_TOOL_ROUNDS - 1));
        assertFalse(Rounds.offersTools(Rounds.MAX_TOOL_ROUNDS));

        assertFalse(Rounds.needsForceNote(Rounds.MAX_TOOL_ROUNDS - 1));
        assertTrue(Rounds.needsForceNote(Rounds.MAX_TOOL_ROUNDS));
    }

    // ---------------------------------------------------------------- 整条轨迹

    /**
     * 拿一串模型行为（T=要工具，A=给正文，E=空手）把循环走一遍，
     * 看它总共问了几次模型、执行了几轮工具、有没有在循环里自己答出来。
     *
     * <p>单点判定对了、组合起来仍可能跑偏（比如「三轮工具之后还允许第四轮带工具」），
     * 所以这里钉整条轨迹。{@code chat 次数} 含最后那次兜底逼问。
     */
    @ParameterizedTest(name = "[{index}] {0} → chat {1} 次，工具 {2} 轮，循环内作答={3}")
    @CsvSource({
            // 直接答，不查库
            "A,    1, 0, true",
            // 查一次再答
            "TA,   2, 1, true",
            // 工具额度刚好用满，第 4 次调用是收束轮
            "TTTA, 4, 3, true",
            // 三轮工具之后收束轮空手：循环结束，再兜底逼一次
            "TTTE, 5, 3, false",
            // 收束轮仍嚷嚷要工具：不认，空正文，同样是兜底一次
            "TTTT, 5, 3, false",
            // 空手两次：第二次就停，剩下的轮次不再烧
            "EE,   3, 0, false",
            // 中间隔着工具轮也照样累计 —— 工具轮只不增不减，不清零
            "ETE,  4, 1, false",
            // 空一次、有正文、收尾：中途有答案就不再计数
            "EA,   2, 0, true",
            // 工具轮之后的空手照样计入
            "TEE,  4, 1, false",
    })
    void loopTrace(String plan, int chatCalls, int toolRounds, boolean answeredInLoop) {
        Trace t = simulate(plan);
        assertThat(t.calls()).as("chat 次数").isEqualTo(chatCalls);
        assertThat(t.rounds()).as("工具轮数").isEqualTo(toolRounds);
        assertThat(t.answeredInLoop()).as("循环内自己答出来").isEqualTo(answeredInLoop);
    }

    private record Trace(int calls, int rounds, boolean answeredInLoop) {
    }

    /** 与 AgentResearchService 的循环同构；只关心轮控，不碰消息与工具。 */
    private static Trace simulate(String plan) {
        int calls = 0;
        int rounds = 0;
        int stalls = 0;
        String finalText = "";
        for (int round = 0; round <= Rounds.MAX_TOOL_ROUNDS; round++) {
            // 脚本用完就重复最后一条，与 FakeResearchLlm 的行为一致
            char reply = plan.charAt(Math.min(calls, plan.length() - 1));
            calls++;
            Rounds.Move move = Rounds.decide(round, reply == 'T', reply != 'A', stalls);
            if (move == Rounds.Move.CALL_TOOLS) {
                rounds++;
                continue;
            }
            if (move == Rounds.Move.ANSWER) {
                finalText = "正文";
                break;
            }
            stalls++;
            if (move == Rounds.Move.GIVE_UP) {
                break;
            }
        }
        boolean answeredInLoop = !finalText.isBlank();
        if (!answeredInLoop) {
            // 兜底强制作答：不论前面怎么停的，都会再来一次不带工具的 chat
            calls++;
        }
        return new Trace(calls, rounds, answeredInLoop);
    }
}
