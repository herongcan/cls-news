package com.herc.clsnews.web;

import java.util.ArrayList;
import java.util.List;

public final class LikePattern {

    // 词太多的 SQL 会拼出一长串 LIKE，收益却归零：8 个词已经能把一句话切完
    private static final int MAX_TERMS = 8;

    private LikePattern() {
    }

    public static String of(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "%%";
        }
        // 顺序不能反：反斜杠必须先转，否则后面新插入的转义符会被二次转义
        String s = raw.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + s + "%";
    }

    // 按空白切词，多个词之间是 AND：整串匹配搜不到「英伟达 暴跌」这种不连写的说法，
    // 而人写关键词时天然会拿空格分隔实体和动作
    public static List<String> terms(String raw) {
        if (raw == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.trim().split("\\s+")) {
            if (part.isEmpty()) {
                continue;
            }
            out.add(of(part));
            if (out.size() >= MAX_TERMS) {
                break;
            }
        }
        return out;
    }
}
