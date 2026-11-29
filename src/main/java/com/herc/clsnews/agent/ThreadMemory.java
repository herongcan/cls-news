package com.herc.clsnews.agent;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class ThreadMemory {

    static final int KEEP = 4;

    static final int MAX_CHARS = 900;

    static final int Q_CHARS = 60;
    static final int A_CHARS = 90;

    static final int FOLD_LIST = 8;

    static final int FOLD_Q_CHARS = 12;

    static final int REFS_PER_TURN = 4;

    private ThreadMemory() {
    }

    public record Turn(String question, String answerText, List<Long> refs) {
    }

    public record Built(String text, Set<Long> refs, int turns) {

        public boolean empty() {
            return text == null || text.isEmpty();
        }
    }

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
