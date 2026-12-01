package com.herc.clsnews.classify;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 两条标题判据的护栏。它们决定「这条要不要分析」和「这条算不算 A 股信号」，
 * 判错的代价分别是「花钱分析一条广告」和「归错栏目」，所以单独钉住。
 */
class TitleRulesTest {

    @Test
    @DisplayName("栏目导流：以【…】开头才算")
    void promo() {
        assertThat(TitleRules.isPromo("【风口研报】某公司订单饱满")).isTrue();
        assertThat(TitleRules.isPromo("【盘中宝】")).isTrue();
        assertThat(TitleRules.isPromo("宁德时代：获得定点")).isFalse();
        assertThat(TitleRules.isPromo("")).isFalse();
        assertThat(TitleRules.isPromo(null)).isFalse();
    }

    @Test
    @DisplayName("公司动作：回购 / 中标 / 停牌这类动词")
    void companyAction() {
        assertThat(TitleRules.isCompanyAction("北京科锐：拟回购公司股份")).isTrue();
        assertThat(TitleRules.isCompanyAction("天有为：收到项目定点通知")).isFalse();
        assertThat(TitleRules.isCompanyAction("某公司：中标 3.2 亿元项目")).isTrue();
        assertThat(TitleRules.isCompanyAction("沪指收涨 1.2%")).isFalse();
        assertThat(TitleRules.isCompanyAction(null)).isFalse();
    }
}
