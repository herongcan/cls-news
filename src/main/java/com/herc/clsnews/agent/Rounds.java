package com.herc.clsnews.agent;

/**
 * 自由提问的轮次控制：这一轮给不给工具、要不要逼一句、拿到回复之后往哪走。
 *
 * <p>这些判断原先散在 {@link AgentResearchService} 的 for 循环里，只能靠整条链路
 * （起库、假模型、脚本）才能验到。抽出来的原因不是「代码更短」，而是**判错代价不对称**：
 * 收束判早了，模型手里还有材料就答不完；判晚了，额度烧在空轮上。所以它得能被参数化
 * 测试逐格覆盖，而不是靠两三个端到端用例碰运气。
 *
 * <p>这里全是纯函数：不读配置、不碰时钟、不看库，入参就是循环里那几个整数和布尔。
 */
public final class Rounds {

    /**
     * 最多几轮「工具调用」。第 {@code MAX_TOOL_ROUNDS} 轮起不再传 schema，只让它作答。
     */
    public static final int MAX_TOOL_ROUNDS = 3;

    /**
     * 空手几轮就放弃。计的是本次提问里「正文为空」的轮数，中间隔着工具轮也不清零 ——
     * 模型把 tool_calls 当正文回是真出现过的形态，一串空轮能把当日额度整段烧掉。
     */
    public static final int STALL_LIMIT = 2;

    private Rounds() {
    }

    /** 本轮怎么处置。循环只按它分支，不再自己算条件。 */
    public enum Move {
        /** 要工具，且这一轮还允许：执行工具，进下一轮 */
        CALL_TOOLS,
        /** 有正文：这就是最终答案，跳出循环 */
        ANSWER,
        /** 空手，但还没到放弃线：记一次，继续下一轮 */
        STALL,
        /** 空手，且已到放弃线：跳出循环 */
        GIVE_UP
    }

    /** round 从 0 数；第 {@code MAX_TOOL_ROUNDS} 轮起就是收束轮。 */
    public static boolean isFinal(int round) {
        return round >= MAX_TOOL_ROUNDS;
    }

    /**
     * 收束轮不传 schema。带着工具的话，模型会把「再查一次」当成合法的下一步，
     * 正文继续空着 —— 这是「最后一轮必须裸答」的全部理由。
     */
    public static boolean offersTools(int round) {
        return !isFinal(round);
    }

    /**
     * 收束轮开头要塞一句「只根据上面已经查到的内容回答」。
     *
     * <p>与 {@link #isFinal} 同源，分开命名是为了让调用点读起来像「为什么要加这句话」，
     * 而不是「这个轮号有什么性质」。将来若出现「不传工具、但不塞提示」的变体，只改这里。
     */
    public static boolean needsForceNote(int round) {
        return isFinal(round);
    }

    /**
     * 拿到本轮回复之后该往哪走。
     *
     * <p>两条顺序上的约定，改动前务必先看测试：
     * <ul>
     *   <li>工具请求优先于正文 —— 模型既给了正文又要工具时，先生效的是工具（正文丢弃）</li>
     *   <li>收束轮的工具请求一律不认 —— schema 都没给，它要工具只可能是旧习惯或幻觉</li>
     * </ul>
     *
     * @param round       从 0 数的轮次
     * @param wantsTools  模型是否要调工具
     * @param answerBlank 正文是否为空（调用方把 null 也算空）
     * @param stallsSoFar 本轮之前已经空手几轮
     */
    public static Move decide(int round, boolean wantsTools, boolean answerBlank, int stallsSoFar) {
        if (offersTools(round) && wantsTools) {
            return Move.CALL_TOOLS;
        }
        if (!answerBlank) {
            return Move.ANSWER;
        }
        return stallsSoFar + 1 >= STALL_LIMIT ? Move.GIVE_UP : Move.STALL;
    }
}
