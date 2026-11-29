package com.herc.clsnews.agent;

/**
 * 把自由问答的确定性步骤翻译成给人看的几行。
 *
 * <p><b>为什么单独成类而不是散在 Service 里</b>：文案有一个共同约束 ——
 * 短、是数字、不含配置项名。散在编排代码里，下一次改动很容易顺手拼一句
 * 「因为第二轮才查到 12 条」进来，而那种句子在手机上会折两行。
 */
public final class Steps {

    private Steps() {
    }

    /**
     * 引用校验步骤。research 的引用来自自然语言正文里的 {@code [[id]]}，
     * 不是结构化 bullets，所以入参是「有效数 + 剥掉数」。
     *
     * @param valid    校验通过的引用数
     * @param stripped 被剥掉的不存在引用数
     */
    public static Step citeLike(int valid, int stripped) {
        if (stripped > 0) {
            return new Step("cite", "引用校验", "剔掉 " + stripped + " 个", "有效 " + valid + " 个");
        }
        return Step.of("cite", "引用校验", "有效 " + valid + " 个");
    }
}
