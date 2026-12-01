package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.AccessLogStore;
import com.herc.clsnews.store.VisitStore;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 访客相关：上报、聚合统计、访问明细（含 CSV 导出）。
 *
 * <p>与新闻接口分开是因为依赖完全不同：这里只要两张访问表 + 配置 + 时钟，
 * 不需要新闻存储、读模型、分析服务。以前这三组路由挤在 {@code NewsController} 里，
 * 想看「明细导出的 CSV 表头在哪定义」得先翻过 300 行新闻逻辑。
 *
 * <p>CSV 与 JSON 的形状都在 {@link AccessLogView}：两者字段必须一一对应，
 * 所以不各自散在控制器里。
 */
@RestController
@RequestMapping("/api")
@Slf4j
public class VisitController {

    public record PingBody(String vid) {
    }

    private final VisitStore visits;
    private final AccessLogStore access;
    private final AppProps props;
    private final Clock clock;

    public VisitController(VisitStore visits, AccessLogStore access, AppProps props, Clock clock) {
        this.visits = visits;
        this.access = access;
        this.props = props;
        this.clock = clock;
    }

    @PostMapping("/visit/ping")
    public Map<String, Object> ping(HttpServletRequest req,
                                    @RequestBody(required = false) PingBody body) {
        boolean trustForwarded = props.getSecurity().isTrustForwardedHeaders();
        String ip = ClientIp.of(req, trustForwarded);
        String day = LocalDate.now(clock).toString();
        // vid 只清洗一次，两张表用同一个值：聚合按它去重，明细按它留档。
        // 各洗各的会出现「明细里有这个人、聚合里没算」的对不上账。
        String vid = AccessLogStore.cleanVid(body == null ? null : body.vid());
        try {
            // 聚合口径：设备标识 + 自然日去重（拿不到 vid 时退回 IP）
            visits.record(ip, vid, day);
            // 明细口径：带设备、UA、vid，有 60 秒限流
            access.record(ip, vid,
                    req.getHeader("User-Agent"), "/", req.getHeader("Referer"));
        } catch (Exception e) {
            log.warn("访客上报失败：{}", e.getMessage());
        }
        return Map.of("ok", true);
    }

    @GetMapping("/visits")
    public Map<String, Object> visitStats(@RequestParam(defaultValue = "7") int days) {
        String today = LocalDate.now(clock).toString();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("today", visits.countToday(today));
        body.put("total", visits.countTotal());
        body.put("hitsToday", visits.hitsToday(today));
        // 明细口径的独立算法：拿 access_log 再算一遍今日人数，用来交叉验证聚合表。
        // 两个数字正常情况下相等或差一两个（明细有 60 秒限流），差很多就是写入出问题了。
        body.put("todayByVid", access.uvOnDay(today));
        body.put("devices", access.deviceStats(today));
        body.put("hours", access.hourHistogram(today));
        body.put("days", visits.recentDays(days));
        return body;
    }

    /**
     * 访问明细，{@code format=csv} 时直接下载。
     *
     * <p>日期严格解析、错了报 400：静默返回今天的记录最误导人 —— 你会以为昨天的数据没了。
     */
    @GetMapping("/visits/logs")
    public ResponseEntity<?> visitLogs(@RequestParam(required = false) String day,
                                       @RequestParam(defaultValue = "50") int limit,
                                       @RequestParam(defaultValue = "0") long before,
                                       @RequestParam(required = false) String ip,
                                       @RequestParam(required = false) String device,
                                       @RequestParam(defaultValue = "json") String format,
                                       HttpServletRequest req) {
        String target = day == null || day.isBlank()
                ? LocalDate.now(clock).toString()
                : day.trim();
        try {
            LocalDate.parse(target);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "day 必须是 yyyy-MM-dd，例如 2026-11-13",
                    "got", target));
        }

        int n = Math.max(1, Math.min(limit, 500));
        List<AccessLogStore.LogRow> rows = access.list(target, ip, device, before, n);
        long total = access.countBy(target, ip, device);
        // 取满一页就认为可能还有：多一次往返换「不必精确算剩余」，和 /api/news 同一策略
        long nextBefore = rows.size() >= n ? rows.get(rows.size() - 1).id() : 0;

        if ("csv".equalsIgnoreCase(format)) {
            return ResponseEntity.ok()
                    // 不带 BOM：curl 管道给 awk/grep 时 BOM 会粘在第一列表头上
                    .header("Content-Type", "text/csv; charset=UTF-8")
                    .header("Content-Disposition", "attachment; filename=\"visits-" + target + ".csv\"")
                    .body(AccessLogView.csv(rows, clock.getZone()));
        }

        boolean trustForwarded = props.getSecurity().isTrustForwardedHeaders();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("day", target);
        // 方便自查：这条 curl 自己是从哪个 IP 进来的，和你刚提交的那条记录对得上就说明按 IP 生效了
        body.put("requesterIp", ClientIp.of(req, trustForwarded));
        body.put("total", total);
        body.put("count", rows.size());
        body.put("hasMore", nextBefore > 0);
        body.put("nextBefore", nextBefore);
        body.put("items", rows.stream().map(r -> AccessLogView.row(r, clock.getZone())).toList());
        return ResponseEntity.ok(body);
    }
}
