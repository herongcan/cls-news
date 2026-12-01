package com.herc.clsnews.agent;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 引用校验：把正文里的 {@code [[id]]} 与「工具真的返回过的 id」对一遍。
 *
 * <p>原先这一步写在 {@code ResearchAnswer.extract} 里，紧挨着落库，两个毛病：
 * <ul>
 *   <li>正文要扫两遍 —— 一遍提取合法引用、一遍统计「模型提到了几个」。两遍的口径
 *       稍有出入（一遍用原始文本、一遍用归一化后的），剔除数就会算错，而它只出现在
 *       一行日志和步骤条上，错了没人会发现</li>
 *   <li>「归一化 / 过滤 / 计数」挤在一起，只能连库带着假模型一起测</li>
 * </ul>
 *
 * <p>现在只有一次扫描：同一遍里既记「提到过哪些 id」，也记「哪些在白名单内」，
 * 剔除数由两个集合大小相减得到，口径不可能不一致。
 */
public final class CitationCheck {

    // 模型偶尔写成 [[#12]]（把工具返回的行首 # 也带进来了），两种都认，统一成 [[12]]
    private static final Pattern REF = Pattern.compile("\\[\\[#?(\\d+)\\]\\]");

    private CitationCheck() {
    }

    /**
     * 校验一段回答正文。
     *
     * @param rawText 模型输出的原文（可为 null）
     * @param allowed 引用白名单：本轮工具返回过、以及本会话历史里出现过的 id
     */
    public static Result check(String rawText, Set<Long> allowed) {
        if (rawText == null) {
            return new Result("", List.of(), 0, 0);
        }
        String text = normalize(rawText);
        Set<Long> allow = allowed == null ? Set.of() : allowed;

        LinkedHashSet<Long> mentioned = new LinkedHashSet<>();
        LinkedHashSet<Long> kept = new LinkedHashSet<>();
        Matcher m = REF.matcher(text);
        while (m.find()) {
            Long id = parse(m.group(1));
            if (id == null) {
                continue;
            }
            mentioned.add(id);
            if (allow.contains(id)) {
                kept.add(id);
            }
        }
        // 两个集合都是按出现顺序去重的，所以 refs 的顺序就是模型叙述的顺序
        return new Result(text, List.copyOf(kept), mentioned.size(), mentioned.size() - kept.size());
    }

    /** {@code [[#12]]} → {@code [[12]]}；其余字符原样保留（被剥掉的标记也留着，前端渲染时再处理）。 */
    private static String normalize(String text) {
        return REF.matcher(text).replaceAll(m -> Matcher.quoteReplacement("[[" + m.group(1) + "]]"));
    }

    /**
     * 解析 id。
     *
     * <p>超长数字直接跳过，不让它把整次回答判成失败：模型偶尔会写 {@code [[123456789012345678901]]}
     * 这种，{@code Long.parseLong} 抛 {@code NumberFormatException} 会把一次正常的回答
     * 变成 502 —— 一个渲染不了的标记而已，忽略比中断合理。
     */
    private static Long parse(String digits) {
        try {
            return Long.valueOf(digits);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 一次校验的结果。
     *
     * @param text      归一化后的正文（落库、给前端、给模型看的都是它）
     * @param refs      有效引用，按出现顺序去重
     * @param mentioned 正文里出现过的不同 id 数（含幻影）
     * @param stripped  被剥掉的 id 数 = {@code mentioned - refs.size()}
     */
    public record Result(String text, List<Long> refs, int mentioned, int stripped) {

        public Result {
            text = text == null ? "" : text;
            refs = refs == null ? List.of() : List.copyOf(refs);
        }

        /** 转成对外形状。判断「有没有答出东西」用它的 {@code empty()}，别在这里另立一个。 */
        public ResearchAnswer answer() {
            return new ResearchAnswer(text, refs);
        }
    }
}
