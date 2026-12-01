package com.herc.clsnews.classify;

import java.util.regex.Pattern;

/**
 * 只吃标题的两条判据，是「规则判定」层里最小的一块。
 *
 * <p>它们各自只服务一个调用方，所以没有做成枚举或策略：
 * <ul>
 *   <li>{@link #isPromo} —— {@code AnalysisService} 用它挡掉栏目导流（{@code 【风口研报】}
 *       这类正文即荐股话术的电报），挡在配额判断之前，不扣次数。</li>
 *   <li>{@link #isCompanyAction} —— {@link NewsBoard} 用它判「这条标题在说某家公司的动作」，
 *       是 A 股栏目的一个信号。</li>
 * </ul>
 *
 * <p>历史上这个类叫 {@code NewsClass}，还带 {@code kind()} / {@code isQuote()} /
 * {@code isOverseas()} / {@code promoTag()} 一整套内容分类，但自 48434af 之后就没有调用方了
 * （摘要卡片改版后不再按类型分流），一起删掉是为了不让「看起来能用」的判据误导后来人。
 */
public final class TitleRules {

    private TitleRules() {
    }

    private static final Pattern COMPANY_ACTION = Pattern.compile(
            "回购|增持|减持|中标|签约|收购|并购|停牌|复牌|业绩预告|定增|配股|分红|重组|易主|借壳|上市|拟"
                    + "|立案|处罚|问询|警示|退市|摘牌|终止上市|冻结|违约");

    /** 栏目导流：标题以【…】开头，正文是荐股话术，没有可分析的信息。 */
    public static boolean isPromo(String title) {
        return title != null && title.startsWith("【");
    }

    /** 标题里有公司动作动词（回购/中标/停牌…）。只用于加栏目信号，不用于过滤。 */
    public static boolean isCompanyAction(String title) {
        return title != null && COMPANY_ACTION.matcher(title).find();
    }
}
