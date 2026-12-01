package com.herc.clsnews.web;

import com.herc.clsnews.store.AccessLogStore;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 访问日志的两种出口：一行 JSON、一份 CSV。
 *
 * <p>两种出口字段**必须一一对应**（CSV 表头就是 JSON 的键序），否则用 CSV 对账的人会以为
 * 少了一列。所以它们放在同一个类里、共用同一份字段顺序。
 *
 * <p>CSV 的转义单独列出来，是因为它是这里唯一会「错得很难看」的地方：UA 里带逗号、
 * 引号（{@code Mozilla/5.0 (Macintosh; ...) "Chrome"}）很常见，漏转义会让整行错位到下一列。
 */
public final class AccessLogView {

    /** 表头也是字段顺序的唯一定义：改这里等于同时改 JSON 与 CSV。 */
    private static final List<String> COLUMNS = List.of(
            "id", "time", "ip", "vid", "device", "os", "browser", "path", "referer", "ua");

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private AccessLogView() {
    }

    /** 一行日志的 JSON 形状。 */
    public static Map<String, Object> row(AccessLogStore.LogRow r, ZoneId zone) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("time", time(r, zone));
        m.put("ts", r.ts());
        m.put("ip", r.ip());
        m.put("vid", r.vid());
        m.put("device", r.device());
        m.put("os", r.os());
        m.put("browser", r.browser());
        m.put("path", r.path());
        m.put("referer", r.referer());
        m.put("ua", r.ua());
        return m;
    }

    /**
     * 整份 CSV，含表头。
     *
     * <p>不带 BOM：curl 管道给 awk/grep 时 BOM 会粘在第一列表头上。
     */
    public static String csv(List<AccessLogStore.LogRow> rows, ZoneId zone) {
        StringBuilder sb = new StringBuilder(String.join(",", COLUMNS)).append('\n');
        for (AccessLogStore.LogRow r : rows) {
            field(sb, String.valueOf(r.id())).append(',');
            field(sb, time(r, zone)).append(',');
            field(sb, r.ip()).append(',');
            field(sb, r.vid()).append(',');
            field(sb, r.device()).append(',');
            field(sb, r.os()).append(',');
            field(sb, r.browser()).append(',');
            field(sb, r.path()).append(',');
            field(sb, r.referer()).append(',');
            field(sb, r.ua()).append('\n');
        }
        return sb.toString();
    }

    /** 时间戳按业务时区渲染：同一份数据在东八区与 UTC 下应显示不同钟点。 */
    private static String time(AccessLogStore.LogRow r, ZoneId zone) {
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(r.ts()), zone).format(TIME_FMT);
    }

    /** 一律加引号、内部引号翻倍：比「只在需要时加」更容易保证不错位。 */
    private static StringBuilder field(StringBuilder sb, String v) {
        sb.append('"');
        if (v != null) {
            sb.append(v.replace("\"", "\"\""));
        }
        return sb.append('"');
    }
}
