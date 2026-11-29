package com.herc.clsnews.agent;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record ResearchAnswer(String text, List<Long> refs) {

    private static final Pattern REF = Pattern.compile("\\[\\[(\\d+)\\]\\]");

    public ResearchAnswer {
        refs = refs == null ? List.of() : List.copyOf(refs);
    }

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
