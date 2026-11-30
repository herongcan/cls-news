package com.herc.clsnews.rag;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.NewsStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Component
public class NewsIndexer {

    private static final Logger log = LoggerFactory.getLogger(NewsIndexer.class);

    private static final int MAX_ERROR_CHARS = 500;

    // 单轮上限：按 batch-size=16 的节奏跑，积压 8700 条要 9 小时（一轮一分钟）。
    // 放大到 200 后同样积压量约 45 分钟；空闲时第一个 chunk 就返回 0 直接跳出，
    // 不会因为这数字大就白烧 embedding 额度
    private static final int MAX_PER_TICK = 200;

    private final AppProps.Rag cfg;
    private final NewsStore store;
    private final EmbeddingClient embedding;
    private final TransactionTemplate tx;

    public NewsIndexer(AppProps props, NewsStore store, EmbeddingClient embedding,
                       PlatformTransactionManager txManager) {
        this.cfg = props.getRag();
        this.store = store;
        this.embedding = embedding;
        this.tx = new TransactionTemplate(txManager);
    }

    // 独立任务，不挂在采集上：embedding 渠道一旦超时，采集的 90 秒节奏会被一起拖住
    @Scheduled(fixedDelayString = "${app.rag.index-interval-ms:60000}", initialDelayString = "45000")
    public void tick() {
        if (!cfg.isIndexEnabled()) {
            return;
        }
        try {
            int n = runBatch(MAX_PER_TICK);
            if (n > 0) {
                log.info("语义索引本轮写入 {} 条", n);
            }
        } catch (Exception e) {
            log.warn("语义索引任务异常：{}", e.toString());
        }
    }

    public int runBatch(int limit) {
        if (!embedding.ready() || limit <= 0) {
            return 0;
        }
        // 一次 HTTP 请求只送 batch-size 条：手动触发传 limit=200 时不能把 200 条塞进一个请求体，
        // 免费档对单请求输入量同样有限制
        int chunk = Math.max(1, cfg.getBatchSize());
        int done = 0;
        // 每轮至少推进 1 条，所以最多 limit 轮；guard 只为防「indexChunk 说成功却没前进」的死循环
        for (int guard = 0; guard < limit && done < limit; guard++) {
            int n = indexChunk(Math.min(chunk, limit - done));
            if (n <= 0) {
                break;
            }
            done += n;
        }
        return done;
    }

    private int indexChunk(int limit) {
        String version = embedding.indexVersion();
        long now = Instant.now().getEpochSecond();
        List<NewsStore.Doc> pending = store.findPendingEmbedding(version, limit, now);
        if (pending.isEmpty()) {
            return 0;
        }

        List<NewsStore.Doc> todo = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        int blank = 0;
        for (NewsStore.Doc doc : pending) {
            String text = docText(doc);
            if (text.isBlank()) {
                store.markEmbeddedOnly(doc.id(), version);
                blank++;
                continue;
            }
            todo.add(doc);
            texts.add(text);
        }
        if (todo.isEmpty()) {
            // 空正文也算推进，否则分块循环会以为没进展而提前停
            return blank;
        }

        List<float[]> vectors;
        try {
            vectors = embedding.embed(texts);
        } catch (Exception e) {
            // 批量失败定位不到具体哪条，整批记一次退避：下轮这些条目会被 next_retry_at 挡掉
            for (NewsStore.Doc doc : todo) {
                recordFailure(doc.id(), version, e);
            }
            log.warn("语义索引整批失败（{} 条）：{}", todo.size(), e.toString());
            return 0;
        }

        int ok = 0;
        for (int i = 0; i < todo.size(); i++) {
            NewsStore.Doc doc = todo.get(i);
            try {
                byte[] blob = Vecs.encode(vectors.get(i));
                int chars = texts.get(i).length();
                tx.executeWithoutResult(s -> store.saveEmbedding(doc.id(), version, blob, chars, now));
                ok++;
            } catch (Exception e) {
                recordFailure(doc.id(), version, e);
            }
        }
        return ok + blank;
    }

    private void recordFailure(long id, String version, Exception e) {
        int attempts = store.embeddingAttempts(id, version) + 1;
        long delay = Math.min(600L * attempts, 86_400L);
        store.recordEmbeddingFailure(id, version, truncate(e.toString()),
                Instant.now().getEpochSecond() + delay);
    }

    private static String docText(NewsStore.Doc doc) {
        String title = doc.title() == null ? "" : doc.title().trim();
        String content = doc.content() == null ? "" : doc.content().trim();
        return content.isEmpty() ? title : title + "\n" + content;
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= MAX_ERROR_CHARS ? s : s.substring(0, MAX_ERROR_CHARS);
    }
}
