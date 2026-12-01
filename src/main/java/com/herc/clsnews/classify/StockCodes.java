package com.herc.clsnews.classify;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 个股代码的归一化：判断属于哪个市场、把各种写法收敛成一个规范形式、用原文代码纠正模型的错。
 *
 * <p>从 {@code ai/DeepSeekAnalyzer} 里拆出来，原因是这三件事都是纯字符串规则 ——
 * 不涉及 HTTP、不涉及提示词，却夹在 400 行的分析器里完全没有测试。拆出来之后
 * {@code StockCodesTest} 可以脱离 Spring 和网络逐条钉住这些边界。
 *
 * <p>两个反直觉的地方（都是实测踩出来的，改之前先看测试）：
 * <ul>
 *   <li>代码前缀比模型自报的 market 可靠：「market 写美股、代码却是 sh600362」出现过。</li>
 *   <li>market 缺失时纯字母**不**推断成美股，否则模型随手写的「OX」会被当成真 ticker 存进库。</li>
 * </ul>
 */
public final class StockCodes {

    public static final String A_SHARE = "A股";
    public static final String HK = "港股";
    public static final String US = "美股";

    private StockCodes() {
    }

    private static final Pattern CN_CODE = Pattern.compile("^(sh|sz|bj)\\d{6}$");
    private static final Pattern HK_CODE = Pattern.compile("^hk\\d{4,5}$");
    private static final Pattern HK_BARE = Pattern.compile("^\\d{4,5}$");
    private static final Pattern US_CODE = Pattern.compile("^[A-Z]{1,5}(\\.[A-Z]{1,2})?$");

    /** 模型没东西可填时会写这些占位词，等同于「没给」。 */
    private static final Set<String> NOISE = Set.of("未标注", "未标", "未知", "无", "-", "null");

    /**
     * 「市场」字段的判定：先看模型自报的市场词，再看代码前缀自证。
     *
     * @param raw  模型给的市场描述，可为空
     * @param code 模型给的代码，可为空
     * @return {@code A股} / {@code 港股} / {@code 美股}，判不出来返回空串（不是 null，调用方直接 isBlank）
     */
    public static String marketOf(String raw, String code) {
        String m = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (m.contains("港股") || m.contains("香港") || m.equals("hk")) {
            return HK;
        }
        if (m.contains("美股") || m.contains("美国") || m.equals("us")) {
            return US;
        }
        if (m.contains("a股") || m.contains("沪深") || m.contains("中国") || m.equals("cn")) {
            return A_SHARE;
        }
        String c = code == null ? "" : code.trim().toLowerCase(Locale.ROOT);
        if (c.startsWith("sh") || c.startsWith("sz") || c.startsWith("bj")) {
            return A_SHARE;
        }
        if (c.startsWith("hk")) {
            return HK;
        }
        return "";
    }

    /**
     * 把代码收敛成规范形式；不合法的返回空串（调用方据此丢弃这个个股）。
     *
     * <p>各市场的规范形式：A 股 {@code sh600362}；港股 {@code hk00700}（纯数字补 {@code hk}）；
     * 美股大写 ticker，去掉 {@code US} 前缀。
     *
     * @param market {@link #marketOf} 的结果，空串表示市场未知
     * @param raw    模型给的原始代码
     */
    public static String canonical(String market, String raw) {
        if (raw == null) {
            return "";
        }
        String c = raw.trim();
        if (c.isEmpty()) {
            return "";
        }
        String lower = c.toLowerCase(Locale.ROOT);
        // 只允许字母数字和点，「未标注」这类中文占位直接出局
        if (NOISE.contains(lower) || !lower.matches("[a-z0-9.]+")) {
            return "";
        }
        return switch (market == null ? "" : market) {
            case A_SHARE -> CN_CODE.matcher(lower).matches() ? lower : "";
            case HK -> {
                if (HK_CODE.matcher(lower).matches()) {
                    yield lower;
                }
                yield HK_BARE.matcher(lower).matches() ? "hk" + lower : "";
            }
            case US -> {
                String u = lower.toUpperCase(Locale.ROOT);
                if (u.startsWith("US") && u.length() > 2) {
                    u = u.substring(2);
                }
                yield US_CODE.matcher(u).matches() ? u : "";
            }
            default -> {
                // 市场未知时只认代码前缀自证的 A 股/港股。纯字母不做美股推断 ——
                // 否则模型写的「OX」会被当成真 ticker 存进去。
                if (CN_CODE.matcher(lower).matches()) {
                    yield lower;
                }
                if (HK_CODE.matcher(lower).matches()) {
                    yield lower;
                }
                yield HK_BARE.matcher(lower).matches() ? "hk" + lower : "";
            }
        };
    }

    /**
     * 从财联社原文的 {@code stock_list} 建「名称 → 代码」索引，用来纠正模型编的代码。
     *
     * <p>模型会编代码（实测把新易盛写成 sz300500，真值是 sz300502），原文的代码才是权威。
     * 只收名称和代码都非空的项；同名重复时后者覆盖前者（沿用拆出来之前的取法）。
     *
     * @param list 已解析的 JSON 数组，null 或非数组返回空 Map
     */
    public static Map<String, String> byName(JsonNode list) {
        if (list == null || !list.isArray()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (JsonNode s : list) {
            String name = s.path("name").asText("");
            String code = s.path("code").asText("");
            if (!name.isBlank() && !code.isBlank()) {
                map.put(name, code);
            }
        }
        return map;
    }
}
