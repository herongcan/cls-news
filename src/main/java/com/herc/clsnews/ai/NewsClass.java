package com.herc.clsnews.ai;

import java.util.Set;
import java.util.regex.Pattern;

public final class NewsClass {

    private NewsClass() {
    }

    public enum Kind {
        PROMO,
        QUOTE,
        TERSE,
        OVERSEAS,
        NORMAL
    }

    private static final Set<String> QUOTE_SUBJECT = Set.of(
            "指数", "期货", "现货", "ETF", "汇率", "国债", "原油", "黄金", "白银", "铜", "钯金", "天然气");

    private static final Pattern QUOTE_MOVE = Pattern.compile("涨|跌|升|破|回落|走低|走高|收窄|扩大");

    private static final Pattern COMPANY_ACTION = Pattern.compile(
            "回购|增持|减持|中标|签约|收购|并购|停牌|复牌|业绩预告|定增|配股|分红|重组|易主|借壳|上市|拟"
                    + "|立案|处罚|问询|警示|退市|摘牌|终止上市|冻结|违约");

    private static final Pattern HAS_DIGIT = Pattern.compile("\\d");

    private static final Set<String> OVERSEAS_WORDS = Set.of(
            "军舰", "总统", "大选", "袭击", "导弹", "航母", "议会", "首相", "王室", "空袭");

    private static final Set<String> FINANCE_WORDS = Set.of(
            "股", "债", "汇", "关税", "贸易", "石油", "原油", "黄金", "铜", "芯片", "半导体",
            "出口", "进口", "通胀", "利率", "央行", "经济", "涨", "跌", "公司", "市场");

    public static final int TERSE_CHARS = 40;

    public static boolean isPromo(String title) {
        return title != null && title.startsWith("【");
    }

    public static Kind kind(String title, String content) {
        if (isPromo(title)) {
            return Kind.PROMO;
        }
        String t = title == null ? "" : title;
        String c = content == null ? "" : content;
        if (isQuote(t)) {
            return Kind.QUOTE;
        }
        if (c.trim().length() < TERSE_CHARS) {
            return Kind.TERSE;
        }
        if (isOverseas(t, c)) {
            return Kind.OVERSEAS;
        }
        return Kind.NORMAL;
    }

    public static boolean isCompanyAction(String title) {
        return title != null && COMPANY_ACTION.matcher(title).find();
    }

    public static boolean isQuote(String title) {
        if (title == null || title.isEmpty()) {
            return false;
        }
        if (isCompanyAction(title)) {
            return false;
        }
        boolean hasSubject = QUOTE_SUBJECT.stream().anyMatch(title::contains);
        return hasSubject && QUOTE_MOVE.matcher(title).find() && HAS_DIGIT.matcher(title).find();
    }

    public static boolean isOverseas(String title, String content) {
        String t = (title == null ? "" : title) + " " + (content == null ? "" : content);
        if (OVERSEAS_WORDS.stream().noneMatch(t::contains)) {
            return false;
        }
        return FINANCE_WORDS.stream().noneMatch(t::contains);
    }

    public static String promoTag(String title) {
        if (title == null) {
            return "【?】";
        }
        int end = title.indexOf('】');
        return end > 1 ? title.substring(0, end + 1) : "【?】";
    }
}
