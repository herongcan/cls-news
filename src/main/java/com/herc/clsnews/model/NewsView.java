package com.herc.clsnews.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * 给前端的视图对象。text 会按 app.display.fulltext 决定是全文还是摘要，
 * analysis 为空表示尚未分析（或没接大模型）。
 *
 * @param board 市场归属：A股 / 港股 / 海外 / 商品。判不出时为 null，前端不渲染标签 ——
 *              用「其他」兜底只是把「我不知道」翻译成了一个看起来像答案的词。
 *              这个字段不入库，每次请求由 {@code NewsBoard} 现算，所以改判据不需要回填历史数据
 */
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
