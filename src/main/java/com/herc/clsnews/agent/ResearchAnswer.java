package com.herc.clsnews.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record ResearchAnswer(String text, List<Long> refs) {

    // 模型偶尔写成 [[#12]]（把工具返回的行首 # 也带进来了），两种都认，统一成 [[12]]
    private static final Pattern REF = Pattern.compile("\\[\\[#?(\\d+)\\]\\]");

    public ResearchAnswer {
        refs = refs == null ? List.of() : List.copyOf(refs);
    }

    public static ResearchAnswer extract(String text, Set<Long> allowed) {
        if (text == null) {
            return new ResearchAnswer("", List.of());
        }
        String normalized = REF.matcher(text)
                .replaceAll(m -> Matcher.quoteReplacement("[[" + m.group(1) + "]]"));
        List<Long> refs = new ArrayList<>();
        Matcher m = REF.matcher(normalized);
        while (m.find()) {
            long id = Long.parseLong(m.group(1));
            if (allowed.contains(id) && !refs.contains(id)) {
                refs.add(id);
            }
        }
        return new ResearchAnswer(normalized, refs);
    }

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
