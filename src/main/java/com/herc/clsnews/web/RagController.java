package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.rag.EmbeddingClient;
import com.herc.clsnews.rag.NewsIndexer;
import com.herc.clsnews.rag.RagSearchService;
import com.herc.clsnews.store.NewsStore;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/rag")
public class RagController {

    private final AppProps.Rag cfg;
    private final RagSearchService search;
    private final NewsIndexer indexer;
    private final EmbeddingClient embedding;
    private final NewsStore store;
    private final SearchThrottle throttle;
    private final boolean trustForwarded;

    public RagController(AppProps props, RagSearchService search, NewsIndexer indexer,
                         EmbeddingClient embedding, NewsStore store, SearchThrottle throttle) {
        this.cfg = props.getRag();
        this.search = search;
        this.indexer = indexer;
        this.embedding = embedding;
        this.store = store;
        this.throttle = throttle;
        this.trustForwarded = props.getSecurity().isTrustForwardedHeaders();
    }

    @GetMapping("/search")
    public Map<String, Object> search(@RequestParam("q") String q,
                                      @RequestParam(value = "from", required = false) String from,
                                      @RequestParam(value = "to", required = false) String to,
                                      @RequestParam(value = "limit", defaultValue = "5") int limit,
                                      @RequestParam(value = "mode", defaultValue = "hybrid") String mode,
                                      HttpServletRequest req) {
        if (!cfg.isSearchEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "语义检索未开启");
        }
        // 每次查询都要调一次 embedding，页面入口开放后这里就是唯一的额度闸门。
        // 游客是所有人共用的一个密码：按账号计等于全站访客共享 30 次/分钟，
        // 一个人刷完其他人就 429，所以游客按 IP 计，只读与可写账号仍按账号
        Object user = req.getAttribute(BasicAuthFilter.USER_ATTR);
        boolean byIp = BasicAuthFilter.ROLE_GUEST.equals(req.getAttribute(BasicAuthFilter.ROLE_ATTR));
        SearchThrottle.Decision d = throttle.acquire(
                byIp || user == null ? "" : user.toString(), ClientIp.of(req, trustForwarded));
        if (!d.allowed()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                    "语义检索每分钟限 " + cfg.getSearchPerMinute() + " 次，请 " + d.retryAfterSec() + " 秒后再试");
        }
        LocalDate fromDate = parseDate(from, "from");
        LocalDate toDate = parseDate(to, "to");

        RagSearchService.Result result = search.search(q, fromDate, toDate, limit, mode);
        List<Map<String, Object>> items = result.items().stream().map(RagController::view).toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("degraded", result.degraded());
        if (!result.note().isBlank()) {
            body.put("note", result.note());
        }
        return body;
    }

    @PostMapping("/index")
    public Map<String, Object> index(@RequestParam(value = "limit", defaultValue = "100") int limit) {
        if (!cfg.isIndexEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "语义索引未开启");
        }
        if (!embedding.ready()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "embedding 未配置");
        }
        int done = indexer.runBatch(Math.max(1, Math.min(limit, 200)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("indexed", done);
        body.putAll(state());
        return body;
    }

    @GetMapping("/state")
    public Map<String, Object> state() {
        String version = embedding.indexVersion();
        long now = Instant.now().getEpochSecond();
        Long last = store.lastEmbeddedAt(version);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("indexEnabled", cfg.isIndexEnabled());
        body.put("searchEnabled", cfg.isSearchEnabled());
        body.put("embeddingReady", embedding.ready());
        body.put("model", embedding.modelName());
        body.put("dimensions", embedding.dimensions());
        body.put("indexVersion", version);
        body.put("embedded", store.countEmbedded(version));
        body.put("pending", store.countPendingEmbedding(version, now));
        body.put("failed", store.countEmbeddingFailures(version, now));
        body.put("lastIndexedAt", last == null ? null : Instant.ofEpochSecond(last).toString());
        return body;
    }

    // Spring 默认不把 reason 写进响应体（include-message=never），前端只会拿到一句笼统的兜底文案。
    // 这几条 429/503 的原因（限几次、等多久、开关没开）恰恰是使用者唯一能自救的信息
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> rejected(ResponseStatusException e) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", e.getStatusCode().toString());
        body.put("message", e.getReason() == null ? "" : e.getReason());
        return ResponseEntity.status(e.getStatusCode()).body(body);
    }

    private static Map<String, Object> view(RagSearchService.Item item) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", item.id());
        m.put("title", item.title());
        m.put("publishTime", Instant.ofEpochSecond(item.publishTime()).toString());
        m.put("snippet", item.snippet());
        m.put("score", item.score());
        if (item.vectorScore() != null) {
            m.put("vectorScore", item.vectorScore());
        }
        if (item.keywordRank() != null) {
            m.put("keywordRank", item.keywordRank());
        }
        if (item.vectorRank() != null) {
            m.put("vectorRank", item.vectorRank());
        }
        return m;
    }

    private static LocalDate parseDate(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, field + " 需为 yyyy-MM-dd");
        }
    }
}
