package com.herc.clsnews.web;

import java.util.ArrayList;
import java.util.List;

/**
 * 解析 {@code ?ids=1,2,3} 这类「逗号拼接的 id 列表」。
 *
 * <p>它是同步轮询接口的参数，脏数据是常态（前端拼接时混进空串、旧页面带着已删的 id），
 * 所以规则是**逐项跳过、不整单失败**：为一个错的 id 让整批状态查询 500，界面会一直转圈，
 * 排查时还看不出是哪个 id 的问题。
 *
 * <p>上限与 {@code /api/news} 的 limit 同一个数量级：前端一次最多刷 200 条，
 * 给更多也不会有对应数量的卡片在等状态。
 */
public final class IdList {

    private static final int MAX = 200;

    private IdList() {
    }

    public static List<Long> parse(String csv) {
        List<Long> out = new ArrayList<>();
        if (csv == null || csv.isBlank()) {
            return out;
        }
        for (String s : csv.split(",")) {
            if (out.size() >= MAX) {
                break;
            }
            try {
                out.add(Long.parseLong(s.trim()));
            } catch (NumberFormatException ignored) {
                // 脏参数直接跳过，不为一个错误的 id 让整个同步请求失败
            }
        }
        return out;
    }
}
