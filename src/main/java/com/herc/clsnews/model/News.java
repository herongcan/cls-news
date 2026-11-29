package com.herc.clsnews.model;

public record News(
        long id,
        String itemId,
        String title,
        String content,
        String url,
        long publishTime,
        String level,
        String stocksJson,
        long createdAt,
        String analysisStatus,
        String analysisJson,
        Long analyzedAt,
        String model
) {
}
