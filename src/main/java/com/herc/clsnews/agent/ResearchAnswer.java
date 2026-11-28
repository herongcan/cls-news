package com.herc.clsnews.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * research（自由提问）的输出契约，与 template 的 {@link Answer} 刻意分开。
 *
 * <p><b>为什么不用 {@link Answer}</b>：template 要的是「标题 + 3–5 条带引用的一句话结论」，
 * 那是给「今日主线」这种结构化简报用的。research 要的是「一段自然语言回答 + 文中的
 * {@code [[id]]} 引用」—— 用户问「英伟达最近怎么了」，他要的是一段连贯的话，
 * 不是三条被拆散的主线。两种形态的字段、校验、渲染都不一样，凑成一个 record 只会让两边都别扭。
 *
 * <p>唯一的共同点是「引用必须可核对」：research 的引用是正文里的 {@code [[id]]}，
 * 白名单是「这次工具调用实际返回过的新闻 id 集合」。模型只能引用它真的查到的，
 * 引用它没查到（或编造）的 id，同样会被剥掉 —— 这是 P2「结论可核对」在自由提问上的同一套落地。
 *
 * @param text 最终回答的正文（自然语言，含 {@code [[id]]} 引用标记）
 * @param refs 校验通过的新闻 id 列表（去重，按出现顺序）
 */
public record ResearchAnswer(String text, List<Long> refs) {

    private static final Pattern REF = Pattern.compile("\\[\\[(\\d+)\\]\\]");

    public ResearchAnswer {
        refs = refs == null ? List.of() : List.copyOf(refs);
    }

    /**
     * 从正文里抽出所有 {@code [[id]]} 引用，并只保留白名单内的。
     *
     * <p>返回「正文 + 合法引用」，越界的引用标记（{@code [[9999]]}）保留在正文里原样
     * （用户能看到模型引了东西），但不进 refs —— 前端据此决定引用的 id 要不要做成可点。
     * 这样比「把非法引用从正文里删掉」更诚实：删掉会让用户以为模型没引用过那个东西。
     *
     * @param text    模型最终回答
     * @param allowed 工具实际返回过的 id 白名单
     */
    public static ResearchAnswer extract(String text, Set<Long> allowed) {
        List<Long> refs = new ArrayList<>();
        if (text != null) {
            Matcher m = REF.matcher(text);
            while (m.find()) {
                long id = Long.parseLong(m.group(1));
                if (allowed.contains(id) && !refs.contains(id)) {
                    refs.add(id);
                }
            }
        }
        return new ResearchAnswer(text == null ? "" : text, refs);
    }

    /** 正文里所有 {@code [[id]]}（含白名单外的），用于「模型引用了但没查到」的统计。 */
    public static Set<Long> allMentionedIds(String text) {
        Set<Long> out = new LinkedHashSet<>();
        if (text == null) {
            return out;
        }
        Matcher m = REF.matcher(text);
        while (m.find()) {
            out.add(Long.parseLong(m.group(1)));
        }
        return out;
    }

    public boolean empty() {
        return text == null || text.isBlank();
    }
}
