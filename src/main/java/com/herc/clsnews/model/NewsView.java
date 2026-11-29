package com.herc.clsnews.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

public record NewsView(
        long id,
        long time,
        String level,
        String title,
        String text,
        String url,
        List<Map<String, String>> stocks,
        JsonNode analysis,
        String analysisStatus,
        String board
) {
}
