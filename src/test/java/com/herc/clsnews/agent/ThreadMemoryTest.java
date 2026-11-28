package com.herc.clsnews.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话记忆的压缩规则测试。
 *
 * <p>要钉死两件事：
 * <ol>
 *   <li><b>指代需要的三样信息不能丢</b>：问过什么、结论是什么、引了哪几条。
 *       少任何一样，「那第二条呢」就答不对。</li>
 *   <li><b>长度有硬上限</b>：30 轮和 300 轮压出来的记忆必须同一个量级 ——
 *       这条是 Step 3 的验收项，不能靠"应该不会太长"。</li>
 * </ol>
 */
class ThreadMemoryTest {

    private static ThreadMemory.Turn turn(String q, String a, Long... refs) {
        return new ThreadMemory.Turn(q, a, List.of(refs));
    }

    @Test
    @DisplayName("没有历史时返回空记忆，调用方据此不加那一段")
    void emptyHistory() {
        assertTrue(ThreadMemory.build(null).empty());
        assertTrue(ThreadMemory.build(List.of()).empty());
        assertEquals(0, ThreadMemory.build(List.of()).turns());
    }

    @Test
    @DisplayName("一轮也要能指代：问题、结论首句、引用 id 三样都在")
    void singleTurnKeepsAllThree() {
        var built = ThreadMemory.build(List.of(
                turn("英伟达最近怎么了", "英伟达本周跌 4.2%，主因是资本开支放缓。支撑面还有两条。", 1201L, 1198L)));

        assertFalse(built.empty());
        assertTrue(built.text().contains("英伟达最近怎么了"), "问题原文要在");
        assertTrue(built.text().contains("资本开支放缓"), "结论要在");
        assertFalse(built.text().contains("支撑面还有两条"), "只取第一句，支撑材料不占预算");
        assertTrue(built.text().contains("1201") && built.text().contains("1198"), "引用 id 要在");
        assertEquals(List.of(1201L, 1198L), List.copyOf(built.refs()));
        assertEquals(1, built.turns());
    }

    @Test
    @DisplayName("引用 id 是并集，跨轮去重")
    void refsAreUnion() {
        var built = ThreadMemory.build(List.of(
                turn("第一问", "答一。", 1L, 2L),
                turn("第二问", "答二。", 2L, 3L)));
        assertEquals(List.of(1L, 2L, 3L), List.copyOf(built.refs()));
    }

    @Test
    @DisplayName("只详细保留最近 4 轮，更早的压成一行「还问过」")
    void keepsRecentOnly() {
        List<ThreadMemory.Turn> hist = new ArrayList<>();
        for (int i = 1; i <= 9; i++) {
            hist.add(turn("第" + i + "个问题", "第" + i + "个结论。", (long) i));
        }
        var built = ThreadMemory.build(hist);

        // 最近四轮：6..9
        assertTrue(built.text().contains("第9个问题"));
        assertTrue(built.text().contains("第6个问题"));
        assertFalse(built.text().contains("[第 5 问]"), "第 5 轮不该被详细保留");
        assertTrue(built.text().contains("更早还有 5 问"), "更早的要有一行折叠说明");
        assertTrue(built.text().contains("第1个问题"), "折叠区至少留问题开头");
        assertEquals(4, built.turns());
    }

    @Test
    @DisplayName("30 轮和 300 轮压出来一样长 —— 这是「token 不线性增长」的硬保证")
    void lengthIsBounded() {
        var t30 = ThreadMemory.build(history(30));
        var t300 = ThreadMemory.build(history(300));

        assertTrue(t30.text().length() <= ThreadMemory.MAX_CHARS,
                "30 轮超预算：" + t30.text().length());
        assertTrue(t300.text().length() <= ThreadMemory.MAX_CHARS,
                "300 轮超预算：" + t300.text().length());
        // 唯一会变的是「更早还有 N 问」里的位数，差几个字符以内
        assertTrue(Math.abs(t300.text().length() - t30.text().length()) < 20,
                "长度应当恒定，实际 30 轮=" + t30.text().length()
                        + " 300 轮=" + t300.text().length());
    }

    private static List<ThreadMemory.Turn> history(int n) {
        List<ThreadMemory.Turn> hist = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
            hist.add(turn("这是第" + i + "个问题，问的是一件和上一个问题不同的事",
                    "这是第" + i + "个结论，先说结论再说支撑。后面还有很长的推导过程不该进记忆。",
                    (long) (1000 + i), (long) (2000 + i)));
        }
        return hist;
    }

    @Test
    @DisplayName("第一句的切分：中文句号/问号/叹号/换行都算，分号不算")
    void firstSentenceBoundaries() {
        assertEquals("先给结论", ThreadMemory.firstSentence("先给结论。再给支撑"));
        assertEquals("是吗", ThreadMemory.firstSentence("是吗？后面还有"));
        assertEquals("注意", ThreadMemory.firstSentence("注意！会跌"));
        assertEquals("第一行", ThreadMemory.firstSentence("第一行\n第二行"));
        // 分号是「先给结论；再给支撑」这种句式的常见连接，切在这里会把结论切丢
        assertEquals("先给结论；再给支撑", ThreadMemory.firstSentence("先给结论；再给支撑。"));
        // 没有句末标点：整段都是第一句
        assertEquals("一句话没说完", ThreadMemory.firstSentence("一句话没说完"));
        assertEquals("", ThreadMemory.firstSentence(null));
        assertEquals("", ThreadMemory.firstSentence("   "));
    }

    @Test
    @DisplayName("超长问题和结论按字符截断并加省略号")
    void clipsLongText() {
        String q = "问".repeat(200);
        String a = "答".repeat(300);
        var built = ThreadMemory.build(List.of(new ThreadMemory.Turn(q, a, List.of())));
        assertTrue(built.text().contains("…"));
        // 问题 60 + 结论 90，加上标签和换行，单轮整块不该超过 200 字符
        assertTrue(built.text().length() < 260, "实际 " + built.text().length());
    }

    @Test
    @DisplayName("空回答的轮次也要留问题 —— 至少能让「上面那个我没答上来的」有指代")
    void emptyAnswerStillKeepsQuestion() {
        var built = ThreadMemory.build(List.of(
                new ThreadMemory.Turn("一个当时没答上的问题", "", List.of())));
        assertTrue(built.text().contains("一个当时没答上的问题"));
        assertFalse(built.text().contains("当时引用"), "没有引用就不该渲染那一行");
    }

    @Test
    @DisplayName("id 0 是「没有引用」的占位，不能渲染成编号 0")
    void zeroIdIsDropped() {
        var built = ThreadMemory.build(List.of(turn("问题", "答。", 0L, 1201L)));
        assertFalse(built.text().contains("0,"), "不该出现 0 号引用");
        assertEquals(List.of(1201L), List.copyOf(built.refs()));
    }
}
