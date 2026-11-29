package com.herc.clsnews.ai;

import java.util.List;

public record AnalysisResult(
        String sentiment,
        double confidence,
        String summary,
        String inference,
        List<String> sectors,
        List<StockImpact> stocks,
        String model
) {

    public record StockImpact(String market, String code, String name, String impact, String reason) {
    }
}
