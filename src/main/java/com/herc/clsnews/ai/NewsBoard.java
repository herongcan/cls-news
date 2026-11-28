package com.herc.clsnews.ai;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 新闻的市场归属标签：A股 / 港股 / 海外 / 商品。
 *
 * <p><b>为什么和 {@link NewsClass} 分开</b>：{@code NewsClass.Kind} 是<b>路由</b>用的
 * （剔除 / 同类合并 / 只给标题），它的 {@code OVERSEAS} 指的是「海外<b>非财经</b>」
 * ——军舰、大选、袭击那类，语义跟这里的「海外市场」正好相反。两件事共用一个枚举，
 * 后面必然有人把标签写错。所以宁可多一个类。
 *
 * <p><b>为什么是「现算」而不是入库</b>：判据全在标题和正文里，不落库就不会有
 * 「规则改了但历史数据还带着旧标签」的错位，也不用为 1000+ 条历史数据写回填脚本。
 * 代价是每次列表请求都跑一遍正则，实测单条不到 20 微秒，一页 10 条可以忽略。
 *
 * <p><b>为什么要这个标签</b>：这个 App 的读者默认按 A 股的逻辑读每一条新闻。
 * 「伦敦金现涨破 2400」按 A 股读会推导出完全错误的结论 —— 标签的作用是提前
 * 告诉读者「这条别用 A 股的框架看」，而不是把新闻分类做得多好看。
 *
 * <p>所有方法都是静态纯函数：无状态、无网络、可单测。
 */
public final class NewsBoard {

    /** A 股：默认语境，标签只起「确认」作用。 */
    public static final String A_SHARE = "A股";
    /** 港股。单列而不是并入海外：港股通、南下资金是 A 股读者真会用来推演的一层。 */
    public static final String HK = "港股";
    /** 海外：美股 / 欧洲 / 日本等境外市场。 */
    public static final String OVERSEAS = "海外";
    /** 商品：期货、现货。 */
    public static final String COMMODITY = "商品";

    private NewsBoard() {
    }

    /**
     * 商品品种词。
     *
     * <p>必须和 {@link #COMMODITY_CONTEXT} 同时命中才判商品 —— 否则「苹果」会把
     * 苹果公司的新闻、「铜」会把铜产业链公司的新闻全吃进来。
     * 这是本类唯一一处不能省的联合判据。
     */
    private static final Set<String> COMMODITY_SUBJECT = Set.of(
            "原油", "黄金", "白银", "沪金", "沪银", "沪铜", "沪铝", "沪镍", "沪锌", "沪铅", "沪锡", "沪胶",
            "铜", "铝", "锌", "镍", "铅", "锡", "螺纹钢", "螺纹", "热卷", "铁矿石", "焦炭", "焦煤", "动力煤",
            "天然气", "大豆", "豆粕", "豆一", "豆二", "菜粕", "玉米", "白糖", "棉花", "棕榈油", "菜油",
            "生猪", "鸡蛋", "苹果", "红枣", "玻璃", "纯碱", "甲醇", "PTA", "乙二醇", "沥青", "燃料油",
            "橡胶", "碳酸锂", "工业硅", "多晶硅", "纸浆", "尿素");

    /** 商品语境词：出现这些才说明讲的是盘面，不是产业链公司。 */
    private static final Pattern COMMODITY_CONTEXT = Pattern.compile(
            "期货|现货|主力合约|合约|结算价|收盘价|夜盘|日盘|涨停|跌停|库存|仓单|基差|持仓|吨|桶|盎司");

    /** 港股：指数与机制名。恒生系公司名不放进来 —— 太容易误伤。 */
    private static final Set<String> HK_WORDS = Set.of(
            "恒生指数", "恒指", "恒生科技", "恒生国企", "港股", "港交所", "H股", "AH股", "A+H",
            "南下资金", "北水", "沪深港通");

    /**
     * 海外：指数、央行、以及财联社高频提及的境外公司。
     *
     * <p>公司名是刻意列进来的：这个 App 的海外新闻十有八九绕不开这几家，
     * 而「英伟达」三个字本身就足以判定这条不是 A 股。列错的代价只是多一个标签，
     * 漏判的代价是读者按 A 股逻辑读了一条美股。
     */
    private static final Set<String> OVERSEAS_WORDS = Set.of(
            "纳指", "纳斯达克", "标普", "道指", "道琼斯", "美股", "美联储", "FOMC", "鲍威尔", "美债",
            "美元指数", "欧洲央行", "欧央行", "拉加德", "日经", "日元", "欧股", "英国央行", "富时",
            "德国DAX", "中概股", "英伟达", "特斯拉", "台积电", "苹果公司", "微软", "谷歌", "亚马逊",
            "Meta", "三星", "SK海力士", "阿斯麦", "ASML", "高通", "博通", "甲骨文", "波音");

    /**
     * A 股：强信号词。
     *
     * <p>刻意只放「只有 A 股才这么说」的词（沪指、创业板、证监会、北向资金…），
     * 不放「个股 / 上市公司 / 回购」这类放之四海皆准的词 —— 后者会让每条新闻
     * 都变成 A 股，标签就失去意义了。
     */
    private static final Set<String> A_SHARE_WORDS = Set.of(
            "沪指", "上证", "深证", "创业板", "科创板", "北证", "北交所", "沪深300", "中证500",
            "中证1000", "上证50", "A股", "两市", "北向资金", "融资余额", "证监会", "上交所", "深交所",
            "沪深交易所", "国常会", "降准", "降息", "LPR", "MLF", "公开市场操作", "人民币中间价",
            "主板", "概念股", "涨停", "跌停", "龙虎榜", "机构调研");

    /**
     * 公告句式：标题以「主体：」开头，如「天有为：收到福田汽车多款仪表项目定点通知」。
     *
     * <p>这是财联社个股公告的固定格式，主体限 12 字以内、必须是中文/字母/数字/*（*ST 那种）。
     * 判它是因为强信号词表再长也覆盖不了几千家上市公司的陈述句，
     * 但「主体：」这个结构本身就能把公告从行业动态里分出来。
     */
    private static final Pattern ANNOUNCE = Pattern.compile("^[\\u4e00-\\u9fa5A-Za-z0-9*]{2,12}：");

    /**
     * 公告语境词：出现这些才说明「主体：」后面讲的是公司经营，而不是转述一条消息。
     *
     * <p>实测踩过的坑：只判「主体：」句式，会把「日媒：日拟将研究引入核潜艇」标成 A 股 ——
     * 财联社大量外电转述也是这个句式。所以句式必须配语境词才是公告。
     */
    private static final Set<String> ANNOUNCE_CONTEXT = Set.of(
            "公司", "股份", "订单", "营收", "净利", "利润", "业绩", "毛利", "产能", "产线", "客户",
            "合同", "控股", "子公司", "股东", "证券", "券商", "基金", "研报", "板块", "个股",
            "市值", "股本", "解禁", "限售", "中标", "工厂", "基地", "门店",
            "项目", "定点", "供货", "销售", "收入", "研发", "专利", "许可", "投产", "扩产");

    /**
     * 媒体转述主体：{@code 日媒：}、{@code 新华社：}、{@code 上证报：}。
     *
     * <p>这类标题<b>不是</b>公司公告，即使后面跟着「拟」「中标」也不能按公告算 ——
     * 外媒的「拟」是政府的拟，跟上市公司无关。判据是主体里出现媒/报/社/新闻，
     * 宁可错杀几个「XX合作社：」这种罕见主体，也不能把国际新闻标成 A 股。
     */
    private static final Pattern MEDIA_SUBJECT =
            Pattern.compile("^[^：:]{0,12}(媒|报|社|新闻|电视台|通讯)[：:]");

    /**
     * 规则判定：一条新闻属于哪个市场。
     *
     * <p><b>判定顺序是商品 → 港股 → 海外 → A股，这个顺序是核心</b>：
     * <ul>
     *   <li>商品最先，因为它最容易被误伤 —— 「沪铜期货涨 3%」同时含「沪」和 A 股语境词，
     *       放后面就会被标成 A 股。但商品判据要求「品种词 + 盘面词」双命中且不含「股」，
     *       所以「黄金股大涨」不会被吃掉，会正常落到 A 股。</li>
     *   <li>港股在海外之前：「恒生科技」里的「科技」不该被读成美股。</li>
     *   <li>A 股最后，作为兜底语义 —— 它是这个 App 的默认语境。所以它的判据分两层：
     *       强信号词（沪指、证监会…）直接判；弱信号（公告句式、公司行为动词）只在
     *       前面三档都不成立、且标题不是媒体转述时才用，
     *       否则「日媒：日拟…」会因为那个「拟」被判成 A 股。</li>
     * </ul>
     *
     * <p><b>已知取舍</b>：一条新闻同时涉两个市场时（「美联储降息对 A 股的影响」），
     * 只取优先级最高的那个（海外）。不做多标签、也不做「双命中就不标」——
     * 前者会把列表挤满，后者的判定边界没法向用户解释清楚。真要精确到这种程度，
     * 该走的是分析结果的覆盖（见 {@link #overlay}），而不是把规则堆得更复杂。
     *
     * @param title   标题
     * @param content 正文，可为 null
     * @return {@link #A_SHARE} / {@link #HK} / {@link #OVERSEAS} / {@link #COMMODITY}，
     *         四个判据都不成立时返回 {@code null}（前端不显示标签，而不是显示「其他」）
     */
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
                || (!media && NewsClass.isCompanyAction(head))) {
            return A_SHARE;
        }
        return null;
    }

    /**
     * 商品判据：品种词 + 盘面语境词，且整段不含「股」。
     *
     * <p>「不含股」这一条是拿字面量近似的实体判断。理由和 {@code NewsClass.isQuote}
     * 用动词表近似「无公司主体」是同一个：财联社的盘面播报句式极其固定，
     * 而产业链公司新闻几乎一定带「股 / 板块 / 概念 / 上市公司」。用字面判比维护品种库稳。
     *
     * <p>代价已确认：会漏掉「股指期货松绑」这类 —— 它含「股」，被判成非商品，
     * 但那本来就是 A 股的事，落到 A 股分支反而是对的。
     */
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

    /**
     * 用分析结果覆盖规则判断。
     *
     * <p>规则只看标题、只能看字面；模型读的是全文，它给的 {@code stocks[].market}
     * 至少在一件事上比规则可靠：这条新闻到底在讲哪个市场的标的。
     * 所以分析结果一回来就以它为准。
     *
     * <p>覆盖规则：只要有一个 A 股标的，就取 A 股 —— 一条新闻里同时出现 A 股和美股时，
     * 对 A 股读者的操作含义永远在 A 股那一侧。没有 A 股才退到港股、再退到海外。
     *
     * <p>商品不参与覆盖：模型的 {@code market} 只有 A股/港股/美股三种取值，
     * 表达不了商品；而且「原油期货涨」分析出来的标的多半是炼化股（A股），
     * 拿它覆盖会把商品条目标成 A 股。所以商品标签只由规则给。
     *
     * @param rule      {@link #of} 的结果，可为 null
     * @param stockMarkets 分析结果里各标的的市场，如 {@code ["A股", "美股"]}，可为 null
     * @return 最终标签，可能为 null
     */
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
