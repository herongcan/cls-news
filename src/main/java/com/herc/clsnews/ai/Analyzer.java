package com.herc.clsnews.ai;

import com.herc.clsnews.model.News;

public interface Analyzer {

    AnalysisResult analyze(News news) throws Exception;

    String modelName();

    default String usage() {
        return "";
    }

    default boolean ready() {
        return true;
    }
}
