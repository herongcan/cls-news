package com.herc.clsnews.rag;

import com.herc.clsnews.support.TestDb;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class VectorSearchTest {

    @TempDir
    Path dir;

    @Test
    void 按点积排序_时间范围含头不含尾() throws Exception {
        JdbcTemplate jdbc = TestDb.create(dir);
        long base = 1_700_000_000L;
        long older = TestDb.insert(jdbc, "older", base);
        long middle = TestDb.insert(jdbc, "middle", base + 3600);
        long boundary = TestDb.insert(jdbc, "boundary", base + 7200);

        put(jdbc, older, "v1", new float[]{1, 0, 0, 0});
        put(jdbc, middle, "v1", new float[]{0.8f, 0.6f, 0, 0});
        put(jdbc, boundary, "v1", new float[]{1, 0, 0, 0});

        List<VectorSearch.Hit> hits = new VectorSearch(jdbc)
                .topK(new float[]{1, 0, 0, 0}, "v1", base, base + 7200, 10);

        // boundary 的发布时间正好等于上界，按 [from, to) 语义必须被排除
        assertThat(hits).extracting(VectorSearch.Hit::newsId).containsExactly(older, middle);
    }

    @Test
    void 限制条数时保留分最高的() throws Exception {
        JdbcTemplate jdbc = TestDb.create(dir);
        long a = TestDb.insert(jdbc, "a", 100);
        long b = TestDb.insert(jdbc, "b", 200);
        put(jdbc, a, "v1", new float[]{0.2f, 0.98f, 0, 0});
        put(jdbc, b, "v1", new float[]{1, 0, 0, 0});

        List<VectorSearch.Hit> hits = new VectorSearch(jdbc)
                .topK(new float[]{1, 0, 0, 0}, "v1", 0, 1000, 1);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).newsId()).isEqualTo(b);
    }

    @Test
    void 其他版本的向量与维度不符的向量都不参与() throws Exception {
        JdbcTemplate jdbc = TestDb.create(dir);
        long v1 = TestDb.insert(jdbc, "v1", 100);
        long v2 = TestDb.insert(jdbc, "v2", 200);
        long wrongDim = TestDb.insert(jdbc, "dim", 300);
        put(jdbc, v1, "v1", new float[]{1, 0, 0, 0});
        put(jdbc, v2, "v2", new float[]{1, 0, 0, 0});
        put(jdbc, wrongDim, "v1", new float[]{1, 0});

        List<VectorSearch.Hit> hits = new VectorSearch(jdbc)
                .topK(new float[]{1, 0, 0, 0}, "v1", 0, 1000, 10);

        assertThat(hits).extracting(VectorSearch.Hit::newsId).containsExactly(v1);
    }

    @Test
    void 编码解码往返不丢精度() {
        float[] raw = {0.25f, -1.5f, 3.75f, 0f};
        float[] back = Vecs.decode(Vecs.encode(raw));
        assertThat(back).containsExactly(raw);
    }

    private static void put(JdbcTemplate jdbc, long id, String version, float[] vec) {
        jdbc.update("""
                INSERT OR REPLACE INTO news_embedding (news_id, index_version, vec, doc_chars, updated_at)
                VALUES (?,?,?,?,?)
                """, id, version, Vecs.encode(vec), 10, 0);
    }
}
