package com.herc.clsnews.classify;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 一条电报属于哪个栏目：A股 / 港股 / 海外 / 商品。
 *
 * <p>纯规则判定，不碰网络、不碰数据库、不依赖配置 —— 同一条新闻在任何部署里都该归到同一个栏目。
 * 输入只有标题和正文，标题是强信号（「媒体转述」句式只认标题），正文负责补充上下文。
 *
 * <p>这个类以前在 {@code ai} 包里，但它跟「怎么调模型」没有关系，只是被
 * {@code read.NewsViewFactory} 用来算 {@code board} 字段。挪到 {@code classify} 是让
 * 「调模型」和「规则判定」两件事不再共用一层。
 */
public final class NewsBoard {

    public static final String A_SHARE = "A股";
    public static final String HK = "港股";
    public static final String OVERSEAS = "海外";
    public static final String COMMODITY = "商品";

    private NewsBoard() {
    }

    private static final Set<String> COMMODITY_SUBJECT = Set.of(
            "原油", "黄金", "白银", "沪金", "沪银", "沪铜", "沪铝", "沪镍", "沪锌", "沪铅", "沪锡", "沪胶",
            "铜", "铝", "锌", "镍", "铅", "锡", "螺纹钢", "螺纹", "热卷", "铁矿石", "焦炭", "焦煤", "动力煤",
            "天然气", "大豆", "豆粕", "豆一", "豆二", "菜粕", "玉米", "白糖", "棉花", "棕榈油", "菜油",
            "生猪", "鸡蛋", "苹果", "红枣", "玻璃", "纯碱", "甲醇", "PTA", "乙二醇", "沥青", "燃料油",
            "橡胶", "碳酸锂", "工业硅", "多晶硅", "纸浆", "尿素");

    private static final Pattern COMMODITY_CONTEXT = Pattern.compile(
            "期货|现货|主力合约|合约|结算价|收盘价|夜盘|日盘|涨停|跌停|库存|仓单|基差|持仓|吨|桶|盎司");

    private static final Set<String> HK_WORDS = Set.of(
            "恒生指数", "恒指", "恒生科技", "恒生国企", "港股", "港交所", "H股", "AH股", "A+H",
            "南下资金", "北水", "沪深港通");

    private static final Set<String> OVERSEAS_WORDS = Set.of(
            "纳指", "纳斯达克", "标普", "道指", "道琼斯", "美股", "美联储", "FOMC", "鲍威尔", "美债",
            "美元指数", "欧洲央行", "欧央行", "拉加德", "日经", "日元", "欧股", "英国央行", "富时",
            "德国DAX", "中概股", "英伟达", "特斯拉", "台积电", "苹果公司", "微软", "谷歌", "亚马逊",
            "Meta", "三星", "SK海力士", "阿斯麦", "ASML", "高通", "博通", "甲骨文", "波音");

    private static final Set<String> A_SHARE_WORDS = Set.of(
            "沪指", "上证", "深证", "创业板", "科创板", "北证", "北交所", "沪深300", "中证500",
            "中证1000", "上证50", "A股", "两市", "北向资金", "融资余额", "证监会", "上交所", "深交所",
            "沪深交易所", "国常会", "降准", "降息", "LPR", "MLF", "公开市场操作", "人民币中间价",
            "主板", "概念股", "涨停", "跌停", "龙虎榜", "机构调研");

    private static final Pattern ANNOUNCE = Pattern.compile("^[\\u4e00-\\u9fa5A-Za-z0-9*]{2,12}：");

    private static final Set<String> ANNOUNCE_CONTEXT = Set.of(
            "公司", "股份", "订单", "营收", "净利", "利润", "业绩", "毛利", "产能", "产线", "客户",
            "合同", "控股", "子公司", "股东", "证券", "券商", "基金", "研报", "板块", "个股",
            "市值", "股本", "解禁", "限售", "中标", "工厂", "基地", "门店",
            "项目", "定点", "供货", "销售", "收入", "研发", "专利", "许可", "投产", "扩产");

    private static final Pattern MEDIA_SUBJECT =
            Pattern.compile("^[^：:]{0,12}(媒|报|社|新闻|电视台|通讯)[：:]");

    public static String of(String title, String content) {
        String t = (title == null ? "" : title) + " " + (content == null ? "" : content);
        if (t.isBlank()) {
            return null;
        }
        if (isCommodity(t)) {
            return COMMODITY;
        }
        if (containsAny(t, HK_WORDS)) {
            return HK;
        }
        if (containsAny(t, OVERSEAS_WORDS)) {
            return OVERSEAS;
        }
        String head = title == null ? "" : title;
        // 媒体转述只认强信号词，不认公告句式和「拟/中标」这类动词
        boolean media = MEDIA_SUBJECT.matcher(head).find();
        boolean announce = !media
                && ANNOUNCE.matcher(head).find()
                && containsAny(t, ANNOUNCE_CONTEXT);
        if (containsAny(t, A_SHARE_WORDS)
                || announce
                || (!media && TitleRules.isCompanyAction(head))) {
            return A_SHARE;
        }
        return null;
    }

    private static boolean isCommodity(String t) {
        if (t.contains("股")) {
            return false;
        }
        boolean subject = COMMODITY_SUBJECT.stream().anyMatch(t::contains);
        return subject && COMMODITY_CONTEXT.matcher(t).find();
    }

    private static boolean containsAny(String text, Set<String> words) {
        for (String w : words) {
            if (text.contains(w)) {
                return true;
            }
        }
        return false;
    }

    public static String overlay(String rule, List<String> stockMarkets) {
        if (COMMODITY.equals(rule)) {
            return rule;
        }
        if (stockMarkets == null || stockMarkets.isEmpty()) {
            return rule;
        }
        if (stockMarkets.contains(A_SHARE)) {
            return A_SHARE;
        }
        if (stockMarkets.contains(HK)) {
            return HK;
        }
        if (stockMarkets.contains("美股")) {
            return OVERSEAS;
        }
        return rule;
    }
}
