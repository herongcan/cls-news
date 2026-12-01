package com.herc.clsnews.read;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 读模型与前端契约的一致性护栏。
 *
 * <p>{@link NewsView} 序列化出来就是前端的 {@code NewsItem}，两边一个用 Java 写、一个用 TypeScript 写，
 * 没法真正共用一份定义。能做到的是：Java 加/删字段而前端没跟时，这里立刻红 —— 而不是等到
 * 「页面上某个字段一直是 undefined」再去翻两个仓库。
 *
 * <p>序列化规则与运行时一致：{@code spring.jackson.default-property-inclusion=non_null}，
 * 所以 null 字段不会出现在响应里，前端才把除 {@code id}/{@code time} 外的字段都标成可选。
 * 这也意味着「加一个可空字段」对前端是纯增量，「删字段」才会炸。
 *
 * <p>它读的是源码文本，不是编译产物：跑测试时工作目录就是项目根（surefire 默认），
 * 所以路径直接写 {@code web/src/api/types.ts}。
 */
class NewsViewContractTest {

    private static final Path FRONTEND_TYPES = Paths.get("web", "src", "api", "types.ts");

    private static final Pattern FIELD = Pattern.compile("^\\s*([A-Za-z_][A-Za-z0-9_]*)\\??:");

    /** 与 Spring Boot 里那个 mapper 一样的空值策略，否则断言的是测试环境的假象。 */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    @Test
    @DisplayName("NewsView 的 JSON 字段与前端 NewsItem 一一对应且顺序一致")
    void javaFieldsMatchFrontendType() throws IOException {
        assertThat(FRONTEND_TYPES).as("前端类型文件应存在于项目根下").exists();

        List<String> javaFields = fieldNames(MAPPER.valueToTree(full()));
        List<String> tsFields = newsItemFields(Files.readString(FRONTEND_TYPES, StandardCharsets.UTF_8));

        // 顺序也断言：Jackson 按 record 组件顺序输出，前端注释里就该是同一串
        assertThat(tsFields)
                .as("前端 NewsItem 的字段必须与 read.NewsView 同步")
                .containsExactlyElementsOf(javaFields);
        assertThat(javaFields).containsExactly(
                "id", "time", "level", "title", "text", "url",
                "stocks", "analysis", "analysisStatus", "board");
    }

    @Test
    @DisplayName("空值不出现在响应里，所以前端那些字段都是可选的")
    void nullFieldsAreOmitted() {
        JsonNode node = MAPPER.valueToTree(new NewsView(1L, 1_700_000_000L, null, null, null, null,
                List.of(), null, "pending", null));

        assertThat(fieldNames(node)).containsExactly("id", "time", "stocks", "analysisStatus");
    }

    @Test
    @DisplayName("结构化字段的嵌套形状：个股是 name/code，结论是原样透传的 JSON")
    void nestedShapes() {
        JsonNode node = MAPPER.valueToTree(full());

        JsonNode stock = node.get("stocks").get(0);
        assertThat(fieldNames(stock)).containsExactlyInAnyOrder("name", "code");
        assertThat(node.get("analysis").path("sentiment").asText()).isEqualTo("bullish");
    }

    private static NewsView full() {
        return new NewsView(1L, 1_700_000_000L, "A", "沪指收涨", "正文", "https://example.com/1",
                List.of(Map.of("name", "贵州茅台", "code", "600519")),
                MAPPER.valueToTree(Map.of("sentiment", "bullish")),
                "done", "A股");
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.fieldNames().forEachRemaining(out::add);
        return out;
    }

    /** 取出 {@code export interface NewsItem { ... }} 这一段里的字段名，忽略注释与空行。 */
    private static List<String> newsItemFields(String source) {
        int start = source.indexOf("interface NewsItem {");
        assertThat(start).as("types.ts 里应有 interface NewsItem").isGreaterThanOrEqualTo(0);
        int end = source.indexOf('}', start);
        assertThat(end).isGreaterThan(start);

        List<String> out = new ArrayList<>();
        for (String line : source.substring(start, end).split("\n")) {
            Matcher m = FIELD.matcher(line);
            if (m.find()) {
                out.add(m.group(1));
            }
        }
        return out;
    }
}
