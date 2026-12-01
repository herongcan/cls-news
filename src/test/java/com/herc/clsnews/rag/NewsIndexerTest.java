package com.herc.clsnews.rag;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.NewsStore;
import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NewsIndexerTest {

    @TempDir
    Path dir;

    private JdbcTemplate jdbc;
    private NewsStore store;
    private EmbeddingClient embedding;
    private NewsIndexer indexer;

    @BeforeEach
    void setUp() throws Exception {
        jdbc = TestDb.create(dir);
        store = new NewsStore(jdbc);
        embedding = mock(EmbeddingClient.class);
        when(embedding.ready()).thenReturn(true);
        when(embedding.indexVersion()).thenReturn("v1");
        indexer = new NewsIndexer(new AppProps(), store, embedding,
                new DataSourceTransactionManager(jdbc.getDataSource()));
    }

    @Test
    void 成功一批_写入向量并推进版本() {
        TestDb.insert(jdbc, "a", 100);
        TestDb.insert(jdbc, "b", 200);
        TestDb.insert(jdbc, "c", 300);
        when(embedding.embed(anyList())).thenReturn(List.of(
                new float[]{1, 0, 0, 0}, new float[]{0, 1, 0, 0}, new float[]{0, 0, 1, 0}));

        int done = indexer.runBatch(10);

        assertThat(done).isEqualTo(3);
        assertThat(store.countEmbedded("v1")).isEqualTo(3);
        assertThat(jdbc.queryForList("SELECT embedding_version FROM news", String.class))
                .containsOnly("v1");
        assertThat(indexer.runBatch(10)).isZero();
    }

    @Test
    void 整批失败_每条进退避表且本轮不再重试() {
        TestDb.insert(jdbc, "a", 100);
        TestDb.insert(jdbc, "b", 200);
        when(embedding.embed(anyList())).thenThrow(new IllegalStateException("429 Too Many Requests"));

        int done = indexer.runBatch(10);

        assertThat(done).isZero();
        assertThat(store.countEmbedded("v1")).isZero();
        long now = Instant.now().getEpochSecond();
        assertThat(store.countEmbeddingFailures("v1", now)).isEqualTo(2);
        assertThat(store.findPendingEmbedding("v1", 10, now)).isEmpty();
        assertThat(jdbc.queryForList("SELECT attempts FROM news_embedding_fail", Integer.class))
                .containsOnly(1);
    }

    @Test
    void 退避到期后重试成功_清掉失败记录() {
        TestDb.insert(jdbc, "a", 100);
        when(embedding.embed(anyList())).thenThrow(new IllegalStateException("超时"));
        indexer.runBatch(10);

        jdbc.update("UPDATE news_embedding_fail SET next_retry_at = 0");
        // 已 stub 成抛异常的方法不能再走 when(...)：求值阶段就会把异常抛出来，必须用 doReturn
        doReturn(List.of(new float[]{1, 0, 0, 0})).when(embedding).embed(anyList());

        assertThat(indexer.runBatch(10)).isEqualTo(1);
        assertThat(store.countEmbedded("v1")).isEqualTo(1);
        assertThat(store.countEmbeddingFailures("v1", Instant.now().getEpochSecond())).isZero();
    }

    @Test
    void 标题正文都空_不调接口直接记为已处理() {
        long id = TestDb.insert(jdbc, "blank", "", "", 100);

        int done = indexer.runBatch(10);

        // 空正文也算推进，分块循环靠这个数判断有没有进展
        assertThat(done).isEqualTo(1);
        verify(embedding, never()).embed(anyList());
        assertThat(jdbc.queryForObject("SELECT embedding_version FROM news WHERE id = ?", String.class, id))
                .isEqualTo("v1");
    }

    @Test
    void 手动大批量_按batch_size分块发请求() {
        for (int i = 0; i < 20; i++) {
            TestDb.insert(jdbc, "n" + i, 100 + i);
        }
        when(embedding.embed(anyList())).thenAnswer(inv -> {
            List<String> in = inv.getArgument(0);
            List<float[]> out = new java.util.ArrayList<>();
            for (int i = 0; i < in.size(); i++) {
                out.add(new float[]{1, 0, 0, 0});
            }
            return out;
        });

        int done = indexer.runBatch(20);

        assertThat(done).isEqualTo(20);
        org.mockito.ArgumentCaptor<List<String>> caps = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(embedding, org.mockito.Mockito.times(2)).embed(caps.capture());
        assertThat(caps.getAllValues().get(0)).hasSize(16);
        assertThat(caps.getAllValues().get(1)).hasSize(4);
    }

    @Test
    void 未就绪时什么都不做() {
        when(embedding.ready()).thenReturn(false);
        TestDb.insert(jdbc, "a", 100);

        assertThat(indexer.runBatch(10)).isZero();
        verify(embedding, never()).embed(anyList());
    }
}
