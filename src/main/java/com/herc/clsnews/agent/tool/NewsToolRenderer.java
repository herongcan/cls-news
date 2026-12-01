package com.herc.clsnews.agent.tool;

import com.herc.clsnews.model.News;
import com.herc.clsnews.read.NewsView;
import com.herc.clsnews.read.NewsViewFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 把新闻渲染成「给模型看的纯文本」。
 *
 * <p>取数一律经 {@link NewsViewFactory#full}：字段名、正文、结论 JSON 的解析规则和 HTTP 出口
 * 用的是同一份读模型，这里只决定怎么排版和给多少字符预算。改动这里等于改所有工具的输出，
 * 所以每处截断的语义都保持原样。
 *
 * <p>它从 {@code ToolRegistry} 里搬出来的唯一原因：五个工具里有四个都要拼同一段文本，
 * 而这段文本的字符预算（8000 / 600）是 prompt 成本的主要变量，只能有一份。
 */
@Component
public class NewsToolRenderer {

    /** 单次工具返回的字符总预算。超了模型会拿到半截材料，所以宁可截断并明说。 */
    static final int MAX_CHARS = 8000;

    /** 单条正文的展示长度。 */
    static final int TEXT_CHARS = 600;

    private final DateTimeFormatter timeFmt;

    private final NewsViewFactory views;

    public NewsToolRenderer(Clock clock, NewsViewFactory views) {
        // 给模型看的时间要和提示词里的「今天/最近」同一个时区，否则模型会按 UTC 理解「今天」
        this.timeFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(clock.getZone());
        this.views = views;
    }

    public String one(News n, boolean withAnalysis) {
        return one(views.full(n), withAnalysis);
    }

    public String many(List<News> items) {
        StringBuilder out = new StringBuilder();
        for (News n : items) {
            String s = one(views.full(n), false);
            if (out.length() > 0 && out.length() + s.length() + 2 > MAX_CHARS) {
                out.append("\n\n[已省略后续条目：单次返回有字符上限，缩小 limit 或用 before 翻页]");
                break;
            }
            if (out.length() > 0) {
                out.append("\n\n");
            }
            out.append(s);
        }
        return out.toString();
    }

    public String clip(String s) {
        return s.length() <= MAX_CHARS ? s : s.substring(0, MAX_CHARS) + "\n\n[已截断，共 " + s.length() + " 字符]";
    }

    private String one(NewsView v, boolean withAnalysis) {
        List<String> lines = new ArrayList<>();
        lines.add("#" + v.id() + "  " + ts(v.time()) + "  [" + nvl(v.level()) + "] "
                + nvl(v.title(), "(无标题)"));
        String body = nvl(v.text());
        lines.add(body.length() > TEXT_CHARS ? body.substring(0, TEXT_CHARS) + "…" : body);
        lines.add("分析: " + nvl(v.analysisStatus()));
        if (withAnalysis && v.analysis() != null) {
            lines.add("结论: " + v.analysis());
        }
        return String.join("\n", lines);
    }

    private String ts(long epoch) {
        if (epoch <= 0) {
            return "-";
        }
        return timeFmt.format(Instant.ofEpochSecond(epoch));
    }

    private static String nvl(String s) {
        return s == null || s.isBlank() ? "-" : s;
    }

    private static String nvl(String s, String fallback) {
        return s == null || s.isBlank() ? fallback : s;
    }
}
