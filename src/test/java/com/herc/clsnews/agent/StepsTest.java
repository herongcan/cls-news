package com.herc.clsnews.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 引用校验那一步的文案：有效与剥掉分开说，数字要能被界面直接读。 */
class StepsTest {

    @Test
    @DisplayName("引用全部有效时说「有效 N 个」，不写「剔掉 0 个」")
    void citeWithoutDrops() {
        Step s = Steps.citeLike(3, 0);

        assertThat(s.k()).isEqualTo("cite");
        assertThat(s.label()).isEqualTo("引用校验");
        assertThat(s.value()).isEqualTo("有效 3 个");
        assertThat(s.hint()).isNull();
    }

    @Test
    @DisplayName("有引用被剥掉时同时给出两个数：留下的与剔掉的")
    void citeWithDrops() {
        Step s = Steps.citeLike(4, 2);

        assertThat(s.value()).isEqualTo("剔掉 2 个");
        assertThat(s.hint()).isEqualTo("有效 4 个");
    }
}
