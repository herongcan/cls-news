package com.herc.clsnews.source;

import com.herc.clsnews.model.RawItem;

import java.util.List;

/**
 * 电报来源。一个实现就是一个可选的 {@code app.source} 取值。
 *
 * <p>实现只管抓，不管调度：{@code IngestJob} 每轮调用一次 {@link #fetch()}，
 * 「按发布时间升序入库」的排序也在那一侧统一做 —— 每个来源各排一遍只会出现两套顺序。
 */
public interface NewsSource {

    /**
     * 配置里写的名字，如 {@code cls-api} / {@code mock}。这是装配键，改了等于改部署配置。
     */
    String id();

    /**
     * 页面上展示的名字（{@code /api/status} 的 {@code source} 字段）。
     *
     * <p>和 {@link #id()} 分开：配置要的是稳定的短标识，展示要的是能看懂的一句话。
     * 老代码把两者混成一个 {@code name()}，结果 {@code mock} 的展示名是「mock (假数据)」，
     * 没法拿来当配置值。
     */
    String label();

    List<RawItem> fetch() throws Exception;
}
