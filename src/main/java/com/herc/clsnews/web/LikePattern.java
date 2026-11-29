package com.herc.clsnews.web;

public final class LikePattern {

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
}
