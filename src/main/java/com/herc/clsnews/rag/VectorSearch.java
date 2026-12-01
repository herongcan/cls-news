package com.herc.clsnews.rag;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Component;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;

@Component
public class VectorSearch {

    public record Hit(long newsId, double score) {
    }

    private final JdbcTemplate jdbc;

    public VectorSearch(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Hit> topK(float[] query, String version, long fromTs, long toTs, int k) {
        return topK(query, version, fromTs, toTs, k, Double.NEGATIVE_INFINITY);
    }

    public List<Hit> topK(float[] query, String version, long fromTs, long toTs, int k, double minScore) {
        if (query == null || query.length == 0 || k <= 0) {
            return List.of();
        }
        // 距离在 Java 里算：SQLite 没有向量扩展，一万条也就几十毫秒，不值得为它引一个原生库
        String sql = """
                SELECT e.news_id, e.vec FROM news_embedding e
                  JOIN news n ON n.id = e.news_id
                 WHERE e.index_version = ?
                   AND n.publish_time >= ? AND n.publish_time < ?
                """;
        PriorityQueue<Hit> heap = new PriorityQueue<>(Comparator.comparingDouble(Hit::score));

        RowCallbackHandler rows = rs -> collect(rs, query, k, minScore, heap);
        jdbc.query(sql, rows, version, fromTs, toTs);

        List<Hit> out = new ArrayList<>(heap);
        out.sort(Comparator.comparingDouble(Hit::score).reversed()
                .thenComparing(Comparator.comparingLong(Hit::newsId).reversed()));
        return out;
    }

    private void collect(ResultSet rs, float[] query, int k, double minScore, PriorityQueue<Hit> heap)
            throws SQLException {
        float[] vec = Vecs.decode(rs.getBytes(2));
        // 维度不符说明这条是别的版本写进来的，宁可跳过也不能算出无意义的分数
        if (vec.length != query.length) {
            return;
        }
        double score = Vecs.dot(query, vec);
        // 不设下限时每一条都会拿到向量名次，RRF 就退化成「向量有的优先」，关键词分支失去意义
        if (score < minScore) {
            return;
        }
        if (heap.size() < k) {
            heap.offer(new Hit(rs.getLong(1), score));
        } else if (score > heap.peek().score()) {
            heap.poll();
            heap.offer(new Hit(rs.getLong(1), score));
        }
    }
}
