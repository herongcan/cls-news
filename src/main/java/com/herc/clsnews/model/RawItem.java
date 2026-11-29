package com.herc.clsnews.model;

public record RawItem(
        String itemId,
        String title,
        String content,
        String url,
        long publishTime,
        String level,
        String stocksJson
) {
}
