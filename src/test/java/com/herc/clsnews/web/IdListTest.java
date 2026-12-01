package com.herc.clsnews.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 脏参数不该让整批状态查询失败 —— 那会让界面一直转圈，且看不出是哪个 id 的问题。
 */
class IdListTest {

    @Test
    @DisplayName("缺参 / 空串返回空列表，不抛错")
    void blankIsEmpty() {
        assertThat(IdList.parse(null)).isEmpty();
        assertThat(IdList.parse("  ")).isEmpty();
    }

    @Test
    @DisplayName("跳过脏项，保留能解析的，顺序不变")
    void skipsDirtyItems() {
        assertThat(IdList.parse("3, abc, 5,,7 ")).containsExactly(3L, 5L, 7L);
    }

    @Test
    @DisplayName("最多 200 个：给更多也不会有对应数量的卡片在等状态")
    void capsAt200() {
        String many = LongStream.rangeClosed(1, 260).mapToObj(String::valueOf)
                .collect(Collectors.joining(","));

        assertThat(IdList.parse(many)).hasSize(200).startsWith(1L);
    }
}
