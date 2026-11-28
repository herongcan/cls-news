package com.herc.clsnews.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 市场标签的规则测试。
 *
 * <p>全离线。<b>重点在反例</b>：正例写错了顶多少一个标签，反例写错了会让读者
 * 拿着错误的框架去读一条新闻 —— 那是这个标签唯一会造成实质伤害的方式。
 * 所以「苹果公司不该被判成商品」「黄金股不该被判成商品」这类断言优先于正例。
 */
class NewsBoardTest {

    @Test
    @DisplayName("A 股：沪指 / 创业板 / 证监会这类只有 A 股才这么说的词")
    void aShare() {
        assertEquals(NewsBoard.A_SHARE, NewsBoard.of("沪指收跌1.2%，两市成交额1.6万亿", null));
        assertEquals(NewsBoard.A_SHARE, NewsBoard.of("创业板指涨超2%，北向资金净买入87亿", null));
        assertEquals(NewsBoard.A_SHARE, NewsBoard.of("证监会：将进一步规范减持行为", null));
    }

    @Test
    @DisplayName("港股 / 海外：恒生系归港股，纳指与境外公司归海外")
    void hkAndOverseas() {
        assertEquals(NewsBoard.HK, NewsBoard.of("恒生科技指数涨2.3%，腾讯领涨", null));
        assertEquals(NewsBoard.HK, NewsBoard.of("南下资金今日净买入港股56亿港元", null));
        assertEquals(NewsBoard.OVERSEAS, NewsBoard.of("纳指涨1.5%创新高，英伟达盘中涨超4%", null));
        assertEquals(NewsBoard.OVERSEAS, NewsBoard.of("美联储主席鲍威尔：通胀回落仍不确定", null));
    }

    @Test
    @DisplayName("商品：品种词 + 盘面词双命中才成立")
    void commodity() {
        assertEquals(NewsBoard.COMMODITY, NewsBoard.of("沪铜主力合约日内涨3%，报79500元/吨", null));
        assertEquals(NewsBoard.COMMODITY, NewsBoard.of("现货黄金突破2400美元/盎司", null));
        assertEquals(NewsBoard.COMMODITY, NewsBoard.of("苹果期货主力合约日内大涨5%", null));
    }

    @Test
    @DisplayName("反例：产业链公司新闻不能被判成商品")
    void commodityFalsePositives() {
        // 「黄金股」讲的是股票，不含盘面词 —— 落到 A 股才是对的
        assertEquals(NewsBoard.A_SHARE, NewsBoard.of("黄金股集体大涨，多股涨停", null));
        // 苹果公司，同样不含盘面词 —— 它是海外，但绝不能是商品
        assertEquals(NewsBoard.OVERSEAS, NewsBoard.of("苹果公司发布新一代芯片，性能提升40%", null));
        // 铜价跌但讲的是冶炼企业利润，也算产业而非盘面
        assertNull(NewsBoard.of("铜价回落，冶炼企业利润承压", null));
    }

    @Test
    @DisplayName("反例：外电转述不是 A 股公告 —— 「日媒：…拟…」里的「拟」是政府的拟")
    void mediaRelayIsNotAnnouncement() {
        // 只有句式 + 「拟」，没有公司经营语境 —— 判成 A 股是实测踩过的坑
        assertNull(NewsBoard.of("日媒：日拟将研究引入核潜艇写进“安保三文件”", null));
        // 但媒体转述里出现强信号词，讲的仍然是 A 股的事
        assertEquals(NewsBoard.A_SHARE, NewsBoard.of("日媒：中国证监会将出台新规", null));
    }

    @Test
    @DisplayName("公告句式 + 经营语境才算 A 股，构成缺一不可")
    void announcementNeedsBoth() {
        assertEquals(NewsBoard.A_SHARE, NewsBoard.of("北京科锐：目前公司配网业务在手订单充足", null));
        assertEquals(NewsBoard.A_SHARE,
                NewsBoard.of("天有为：收到福田汽车多款仪表及显示屏项目定点通知", null));
        // 有冒号但讲的是行业动态，不算公告
        assertNull(NewsBoard.of("某地：发布暴雨橙色预警", null));
    }

    @Test
    @DisplayName("判不出就返回 null，不编一个「其他」")
    void unknownIsNull() {
        assertNull(NewsBoard.of("某地发布暴雨橙色预警", null));
        assertNull(NewsBoard.of("", null));
        assertNull(NewsBoard.of(null, null));
    }

    @Test
    @DisplayName("正文也参与判定：标题没说清的，正文补上")
    void contentCounts() {
        assertEquals(NewsBoard.COMMODITY,
                NewsBoard.of("大宗商品普涨", "原油期货涨2%，铁矿石主力合约涨1.8%"));
    }

    @Test
    @DisplayName("分析结果覆盖规则：标的市场比标题字面更可信")
    void overlayByAnalysis() {
        // 规则判成海外（英伟达），但模型读了全文，标的全是 A 股供应链 —— 以分析为准
        assertEquals(NewsBoard.A_SHARE,
                NewsBoard.overlay(NewsBoard.OVERSEAS, List.of("A股", "A股")));
        // 有 A 股标的时永远取 A 股：对 A 股读者的操作含义在那一侧
        assertEquals(NewsBoard.A_SHARE,
                NewsBoard.overlay(NewsBoard.OVERSEAS, List.of("美股", "A股")));
        assertEquals(NewsBoard.HK, NewsBoard.overlay(NewsBoard.OVERSEAS, List.of("港股")));
        assertEquals(NewsBoard.OVERSEAS, NewsBoard.overlay(NewsBoard.A_SHARE, List.of("美股")));
    }

    @Test
    @DisplayName("商品不参与覆盖：模型只有 A股/港股/美股 三种 market，拿它覆盖会把商品标成 A 股")
    void commodityNotOverridden() {
        assertEquals(NewsBoard.COMMODITY,
                NewsBoard.overlay(NewsBoard.COMMODITY, List.of("A股")));
    }

    @Test
    @DisplayName("没有分析结果时保持规则判断")
    void overlayKeepsRuleWhenNoStocks() {
        assertEquals(NewsBoard.HK, NewsBoard.overlay(NewsBoard.HK, List.of()));
        assertEquals(NewsBoard.HK, NewsBoard.overlay(NewsBoard.HK, null));
        assertNull(NewsBoard.overlay(null, List.of()));
    }
}
