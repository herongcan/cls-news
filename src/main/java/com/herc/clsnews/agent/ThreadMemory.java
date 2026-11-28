package com.herc.clsnews.agent;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 会话记忆：把同一个 {@code thread_id} 下的历次问答压成一段可塞进 prompt 的文本。
 *
 * <h2>为什么是「确定性摘要」而不是让模型总结</h2>
 * 让模型滚动总结历史，每一轮都要多一次调用 —— 追问本来就比首问便宜（首问要检索，
 * 追问多半直接拿上一轮的材料作答），结果记忆开销把这点便宜吃光，还多一层「摘要本身
 * 可能编错」的风险。而真正需要被记住的信息只有三样：<b>问过什么、结论是什么、引了哪几条</b>。
 * 这三样都是现成的（{@code params_json} / {@code answer_json} / {@code citations_json}），
 * 拼一下就有，0 token、可单测、行为完全可预期。
 *
 * <h2>验收集的第 2 条：30 轮后 token 不线性增长</h2>
 * 靠两条硬约束，不是靠"大概不会太长"：
 * <ol>
 *   <li>只详细保留最近 {@value #KEEP} 轮；更早的压成一行「还问过：A、B、C」。</li>
 *   <li>整段文本有字符上限 {@value #MAX_CHARS}，超了从最早的开始丢。</li>
 * </ol>
 * 所以在第 3 轮和第 300 轮，这段记忆的长度是同一个量级。
 *
 * <h2>为什么要连引用 id 一起记</h2>
 * 「那第二条呢」的正确答案通常就在上一轮引用的那几条里。如果只记文字不记 id，
 * 模型会知道「上一轮说了三个原因」，但不知道那三个原因对应库里哪几条 ——
 * 它只能重新检索一遍，或者编三个编号。把 id 一起带进白名单，指代才真的落得下去。
 *
 * <p>白名单放行历史 id 不违反 P2：这些 id 是<b>当时工具真的返回过</b>的，
 * 不是模型编的；它们现在仍然在库里（新闻不会因为我们没查就消失）。
 */
public final class ThreadMemory {

    /** 详细保留的轮数。4 轮够覆盖「上一轮说的第二条」「再上面那个」这类指代。 */
    static final int KEEP = 4;

    /** 整段记忆的字符上限。约 900 汉字 ≈ 600 token，与一次检索的结果量级相当。 */
    static final int MAX_CHARS = 900;

    /** 单轮里问题与结论各自的截断长度。 */
    static final int Q_CHARS = 60;
    static final int A_CHARS = 90;

    /** 折叠区最多列几条更早的提问。再多也没有指代价值。 */
    static final int FOLD_LIST = 8;

    /** 折叠区每条问题的截断长度。 */
    static final int FOLD_Q_CHARS = 12;

    /** 每轮最多带几个引用 id。多的对指代无用，只占地方。 */
    static final int REFS_PER_TURN = 4;

    private ThreadMemory() {
    }

    /**
     * 一轮历史问答。
     *
     * @param question   用户当时问的原文
     * @param answerText 模型当时的回答正文（含 {@code [[id]]} 标记）
     * @param refs       当时校验通过的引用 id
     */
    public record Turn(String question, String answerText, List<Long> refs) {
    }

    /**
     * 压好的记忆。
     *
     * @param text  要拼进 system 的文本；没有历史时为空串（调用方据此不加这一段）
     * @param refs  历史引用 id 的并集，调用方要把它们并进引用白名单
     * @param turns 实际被详细保留的轮数，排查用
     */
    public record Built(String text, Set<Long> refs, int turns) {

        public boolean empty() {
            return text == null || text.isEmpty();
        }
    }

    /**
     * 把历史压成一段文本。
     *
     * @param history 历史问答，<b>按时间正序</b>（最早的在前）。传 null 或空都返回空记忆
     */
    public static Built build(List<Turn> history) {
        if (history == null || history.isEmpty()) {
            return new Built("", Set.of(), 0);
        }

        // 从最近往前试算：预算用完了就停。宁可少记一轮，也不要让记忆挤掉检索结果 ——
        // 检索结果才是这次回答的依据，记忆只是让指代有处可指。
        int total = history.size();
        int budget = MAX_CHARS;

        // 先算折叠区那一行要不要、多长，给它预留
        String folded = "";
        if (total > KEEP) {
            folded = foldEarlier(history.subList(0, total - KEEP), total - KEEP);
            budget -= folded.length();
        }

        int kept = 0;
        for (int i = total - 1; i >= 0 && kept < KEEP; i--) {
            int len = render(i + 1, history.get(i)).length();
            if (len > budget) {
                break;
            }
            budget -= len;
            kept++;
        }

        if (kept == 0 && folded.isEmpty()) {
            return new Built("", Set.of(), 0);
        }

        // 确定窗口后再正序生成，这样引用 id 的并集也是按时间正序的 ——
        // 倒序收集会让「第 1 轮引了 1201、第 2 轮引了 1198」在文本里变成 1198 在前，
        // 而模型读到的编号顺序和它自己的叙述顺序不一致时，指代会更容易错位。
        int start = total - kept;
        StringBuilder sb = new StringBuilder(MAX_CHARS + 64);
        sb.append("（本会话此前的提问记录，用于理解「那第二条」「上面说的」这类指代。\n")
                .append(" 它是背景，不是这次的材料：回答时该检索还是要检索，引用规则不变。）\n");
        if (!folded.isEmpty()) {
            sb.append(folded).append('\n');
        }
        Set<Long> refs = new LinkedHashSet<>();
        for (int i = start; i < total; i++) {
            ThreadMemory.Turn t = history.get(i);
            sb.append(render(i + 1, t)).append('\n');
            for (Long id : t.refs()) {
                if (id != null && id > 0) {
                    refs.add(id);
                }
            }
        }
        return new Built(sb.toString().trim(), refs, kept);
    }

    /** 一轮的渲染：问题一行、结论一行、引用一行。 */
    private static String render(int seq, Turn t) {
        StringBuilder sb = new StringBuilder();
        sb.append("[第 ").append(seq).append(" 问] ").append(clip(t.question(), Q_CHARS)).append('\n');
        String a = firstSentence(t.answerText());
        if (!a.isEmpty()) {
            sb.append("  ↳ ").append(clip(a, A_CHARS)).append('\n');
        }
        // id 必须 > 0：0 是「没有引用」的占位值，渲染成「当时引用：0」会让模型以为
        // 库里真有一条编号 0 的电报
        List<Long> refs = t.refs() == null ? List.of()
                : t.refs().stream().filter(id -> id != null && id > 0).toList();
        if (!refs.isEmpty()) {
            sb.append("  ↳ 当时引用：");
            int n = Math.min(refs.size(), REFS_PER_TURN);
            for (int i = 0; i < n; i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(refs.get(i));
            }
            if (refs.size() > n) {
                sb.append(" 等 ").append(refs.size()).append(" 条");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 更早的轮次压成一行：只留问题开头，结论整个不要。 */
    private static String foldEarlier(List<Turn> older, int totalOlder) {
        // 只取最近的 FOLD_LIST 条，越早的连问题都不留 —— 十轮以前的问法对指代没有意义
        int from = Math.max(0, older.size() - FOLD_LIST);
        StringBuilder sb = new StringBuilder();
        sb.append("（更早还有 ").append(totalOlder).append(" 问：");
        for (int i = from; i < older.size(); i++) {
            if (i > from) {
                sb.append('、');
            }
            sb.append(clip(older.get(i).question(), FOLD_Q_CHARS));
        }
        if (from > 0) {
            sb.append(" 等");
        }
        sb.append("。结论已省略）");
        return sb.toString();
    }

    /**
     * 取回答的第一句。
     *
     * <p>为什么只要第一句：详细块里每轮只值两三行，而回答的结论<b>一定</b>在第一句
     * （SYSTEM 里要求「先给结论，再给支撑」）。取整段会把预算全花在最近一轮的支撑材料上，
     * 反而挤掉更早的轮次 —— 而指代恰恰经常指向更早的那一轮。
     */
    static String firstSentence(String text) {
        if (text == null) {
            return "";
        }
        String s = text.strip();
        if (s.isEmpty()) {
            return "";
        }
        // 句末标点：中英文句号、问号、叹号、换行。分号不算 —— 「先给结论；再给支撑」很常见
        int cut = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '\n') {
                cut = i;
                break;
            }
        }
        return cut >= 0 ? s.substring(0, cut) : s;
    }

    /** 按字符截断并加省略号。注意是按 code point 数，不是字节 —— 中文一个算一个。 */
    static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.strip().replace('\n', ' ');
        if (t.length() <= max) {
            return t;
        }
        return t.substring(0, max) + "…";
    }
}
