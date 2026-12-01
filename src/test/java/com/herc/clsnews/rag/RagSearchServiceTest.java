package com.herc.clsnews.rag;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.herc.clsnews.support.TestClock;

class RagSearchServiceTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final LocalDate DAY = LocalDate.of(2026, 11, 20);

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private NewsStore store;
    private EmbeddingClient embedding;
    private RagSearchService service;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
        embedding = mock(EmbeddingClient.class);
        when(embedding.ready()).thenReturn(true);
        when(embedding.indexVersion()).thenReturn("v1");
        when(embedding.embedQuery(anyString())).thenReturn(new float[]{1, 0, 0, 0});

        AppProps props = new AppProps();
        props.getRag().setTopK(20);
        props.getRag().setDefaultDays(180);
        service = new RagSearchService(props, store, embedding, new VectorSearch(jdbc), TestClock.cst());
    }

    @Test
    void 混合检索_两路都命中的排最前() {
        long a = insert("a", "降准 落地", "央行宣布全面降准", 9);
        long b = insert("b", "降准 影响", "降准对银行的影响", 10);
        long c = insert("c", "流动性宽松", "银行间市场资金面明显转松", 11);
        put(a, new float[]{1, 0, 0, 0});
        put(b, new float[]{0.2f, 0.98f, 0, 0});
        put(c, new float[]{0.99f, 0.14f, 0, 0});

        RagSearchService.Result result = service.search("降准", DAY, DAY, 5, "hybrid");

        assertThat(result.degraded()).isFalse();
        assertThat(result.items()).extracting(RagSearchService.Item::id).containsExactly(a, b, c);
        // A 关键词排第 2、向量排第 1；B 关键词第 1；C 只有向量第 2
        assertThat(result.items().get(0).keywordRank()).isEqualTo(2);
        assertThat(result.items().get(0).vectorRank()).isEqualTo(1);
        assertThat(result.items().get(1).keywordRank()).isEqualTo(1);
        assertThat(result.items().get(1).vectorRank()).isNull();
        assertThat(result.items().get(2).keywordRank()).isNull();
        // 余弦要单独给：hybrid 的 score 是 RRF 融合分（0.0x 量级），拿它判相关度是错的
        assertThat(result.items().get(0).vectorScore()).isNotNull();
        assertThat(result.items().get(2).vectorScore()).isNotNull();
        // 只被关键词命中的条目没有余弦分，调用方据此按字面精确匹配处理
        assertThat(result.items().get(1).vectorScore()).isNull();
    }

    @Test
    void 向量失败_退回关键词并标记降级() {
        long a = insert("a", "降准 落地", "央行宣布全面降准", 9);
        insert("b", "别的新闻", "与检索无关", 10);
        when(embedding.embedQuery(anyString())).thenThrow(new IllegalStateException("connect timeout"));

        RagSearchService.Result result = service.search("降准", DAY, DAY, 5, "hybrid");

        assertThat(result.degraded()).isTrue();
        assertThat(result.note()).contains("退回关键词");
        assertThat(result.items()).extracting(RagSearchService.Item::id).containsExactly(a);
    }

    @Test
    void 未配置embedding_仍然只靠关键词可用() {
        when(embedding.ready()).thenReturn(false);
        long a = insert("a", "降准 落地", "央行宣布全面降准", 9);

        RagSearchService.Result result = service.search("降准", DAY, DAY, 5, "hybrid");

        assertThat(result.degraded()).isTrue();
        assertThat(result.items()).extracting(RagSearchService.Item::id).containsExactly(a);
        verify(embedding, never()).embedQuery(anyString());
    }

    @Test
    void 纯向量模式在未配置时如实说明不可用而不是假装降级() {
        when(embedding.ready()).thenReturn(false);
        insert("a", "降准 落地", "央行宣布全面降准", 9);

        RagSearchService.Result result = service.search("降准", DAY, DAY, 5, "vector");

        assertThat(result.items()).isEmpty();
        // 用户明确只要向量结果，就没有「退回关键词」这回事，文案不能骗人
        assertThat(result.note()).contains("向量检索不可用").doesNotContain("退回");
        assertThat(result.degraded()).isFalse();
    }

    @Test
    void 纯关键词模式不调用向量接口() {
        insert("a", "降准 落地", "央行宣布全面降准", 9);

        RagSearchService.Result result = service.search("降准", DAY, DAY, 5, "keyword");

        assertThat(result.items()).hasSize(1);
        assertThat(result.degraded()).isFalse();
        verify(embedding, never()).embedQuery(anyString());
    }

    @Test
    void 时间范围两端含当天_邻日不串() {
        insert("before", "降准 前一日", "降准", -1);
        long today = insert("today", "降准 当日", "降准", 9);
        insert("after", "降准 次日", "降准", 33);

        RagSearchService.Result result = service.search("降准", DAY, DAY, 5, "keyword");

        assertThat(result.items()).extracting(RagSearchService.Item::id).containsExactly(today);
    }

    @Test
    void 空检索词直接返回空() {
        RagSearchService.Result result = service.search("  ", DAY, DAY, 5, "hybrid");

        assertThat(result.items()).isEmpty();
        assertThat(result.note()).contains("检索词为空");
    }

    @Test
    void 起止日期颠倒返回空而不报错() {
        RagSearchService.Result result = service.search("降准", DAY, DAY.minusDays(1), 5, "keyword");

        assertThat(result.items()).isEmpty();
        assertThat(result.note()).contains("晚于");
    }

    private long insert(String itemId, String title, String content, int hourOffset) {
        long ts = DAY.atStartOfDay(ZONE).plusHours(hourOffset).toEpochSecond();
        return TestDb.insert(jdbc, itemId, title, content, ts);
    }

    private void put(long newsId, float[] vec) {
        jdbc.update("""
                INSERT OR REPLACE INTO news_embedding (news_id, index_version, vec, doc_chars, updated_at)
                VALUES (?,?,?,?,?)
                """, newsId, "v1", Vecs.encode(vec), 10, 0);
    }
}
