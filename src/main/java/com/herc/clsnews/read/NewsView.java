package com.herc.clsnews.read;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * 读模型：一条电报对外的唯一形状。
 *
 * <p>改造前「一条电报长什么样」有四处各自拼装：HTTP 的 {@code NewsView}、工具的提示词文本、
 * 分析状态的轮询接口、以及前端手写的 {@code NewsItem}。字段只加在一个地方、另外三处忘了跟，
 * 表现是「页面上有、模型看不到」或者「接口有、前端不认」，而且都要靠人肉比对才发现。
 *
 * <p>现在这个 record 是唯一形状，拼装只在 {@link NewsViewFactory} 里做一次，出口各自渲染：
 * <ul>
 *   <li>HTTP：Jackson 直接序列化本 record，字段名就是前端契约</li>
 *   <li>提示词：{@code agent.tool.NewsToolRenderer} 把它排成给模型看的纯文本</li>
 * </ul>
 *
 * <p>字段语义：
 * <ul>
 *   <li>{@code text} —— 展示用正文，{@code app.display.fulltext=false} 时被截到 60 字（HTTP 出口）；
 *       工具走完整正文，长度预算由渲染器管</li>
 *   <li>{@code analysis} —— 已解析的结论 JSON，存坏的 JSON 一律当「没分析」，不让列表整个 500</li>
 *   <li>{@code board} —— 栏目（A股/港股/海外/商品），规则见 {@code classify.NewsBoard}</li>
 * </ul>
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
