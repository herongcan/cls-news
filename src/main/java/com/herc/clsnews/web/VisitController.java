package com.herc.clsnews.web;

import com.herc.clsnews.config.AppProps;
import com.herc.clsnews.store.AccessLogStore;
import com.herc.clsnews.store.VisitStore;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

@RestController
@RequestMapping("/api/visit")
public class VisitController {

    private static final Logger log = LoggerFactory.getLogger(VisitController.class);

    public record PingBody(String vid) {
    }

    private final VisitStore visits;
    private final AccessLogStore access;
    private final AppProps props;

    public VisitController(VisitStore visits, AccessLogStore access, AppProps props) {
        this.visits = visits;
        this.access = access;
        this.props = props;
    }

    @PostMapping("/ping")
    public Map<String, Object> ping(HttpServletRequest req,
                                    @RequestBody(required = false) PingBody body) {
        boolean trustForwarded = props.getSecurity().isTrustForwardedHeaders();
        String ip = ClientIp.of(req, trustForwarded);
        String day = LocalDate.now(ZoneId.systemDefault()).toString();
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
}
