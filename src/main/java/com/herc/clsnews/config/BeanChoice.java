package com.herc.clsnews.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 「按配置挑一个实现」的唯一实现处。
 *
 * <p>改造前每个实现自己在类上挂 {@code @ConditionalOnProperty(havingValue = "xxx")}，
 * 配置里填的名字和注解里的字符串是两份互不相干的事实：拼错一个字母，容器里就一个实现都没有，
 * 启动报 {@code NoSuchBeanDefinitionException: NewsSource} —— 既看不出是拼错、也看不到有哪些可选。
 * 加第三种实现时，还要记得去新类上再抄一条注解。
 *
 * <p>现在实现自己声明 {@code id()}，装配点拿 {@link #indexById} 建索引、用 {@link #pick} 按配置选，
 * 重名与未知取值都在启动期失败，并且报错里带「可用」清单。
 */
public final class BeanChoice {

    private BeanChoice() {
    }

    /**
     * 按 id 建索引，保持注入顺序（{@code @Order} 会被 Spring 排好）。
     *
     * <p>重名必须启动失败：静默覆盖会让其中一个实现永远选不到，而报错现场离这里很远。
     */
    public static <T> Map<String, T> indexById(String what, List<T> candidates, Function<T, String> id) {
        Map<String, T> byId = new LinkedHashMap<>();
        for (T candidate : candidates) {
            String key = id.apply(candidate);
            if (key == null || key.isBlank()) {
                throw new IllegalStateException(what + "：实现未声明 id：" + candidate.getClass().getName());
            }
            if (byId.putIfAbsent(key, candidate) != null) {
                throw new IllegalStateException(what + "：id 重复 " + key + "（" + candidate.getClass().getName() + "）");
            }
        }
        if (byId.isEmpty()) {
            throw new IllegalStateException(what + "：没有任何实现注册");
        }
        return byId;
    }

    /**
     * 按配置取值挑一个；配置留空则用 {@code fallbackId}（保持原来 {@code matchIfMissing} 的语义）。
     *
     * @param key 配置项名字，只用于报错，如 {@code app.source}
     */
    public static <T> T pick(String what, String key, Map<String, T> byId, String wanted, String fallbackId) {
        String id = wanted == null || wanted.isBlank() ? fallbackId : wanted.trim();
        T chosen = byId.get(id);
        if (chosen == null) {
            throw new IllegalStateException(key + "=" + id + " 没有对应实现，可用："
                    + String.join("、", byId.keySet()));
        }
        return chosen;
    }
}
