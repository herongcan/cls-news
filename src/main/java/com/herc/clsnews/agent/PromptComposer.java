package com.herc.clsnews.agent;

import com.herc.clsnews.agent.tool.NewsTool;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 系统提示词装配。
 *
 * <p>提示词分两层，各归各的归属：
 * <ul>
 *   <li><b>模板</b>：{@code resources/prompts/agent-system.md}。人格、回答规则、防注入要求 ——
 *       改这些不该动 Java，也不该重新编译。</li>
 *   <li><b>工具相关段落</b>：由工具自己通过 {@link NewsTool#promptSection()} 提供。
 *       工具被 {@code @ConditionalOnProperty} 关掉时，它的段落跟着消失，
 *       不会出现「提示词介绍了不存在的工具」这种模型只能瞎试的状态。</li>
 * </ul>
 *
 * <p>拼装结果在构造期算一次就定稿：注册表在这个 Bean 之后不再变化，
 * 每问一次重算只是白烧 CPU。
 */
@Component
public class PromptComposer {

    static final String RESOURCE = "prompts/agent-system.md";

    /** 模板占位符：替换成「没有独立段落」的工具名，用 / 分隔。 */
    static final String TOOL_LIST = "{{tools}}";

    private final String system;

    public PromptComposer(ToolRegistry tools) {
        this.system = compose(tools, load(RESOURCE));
    }

    /** 完整的 system prompt（会话记忆另行追加，不在这里）。 */
    public String system() {
        return system;
    }

    private static String compose(ToolRegistry tools, String template) {
        List<String> names = new ArrayList<>();
        List<String> sections = new ArrayList<>();
        for (ToolRegistry.Entry e : tools.entries()) {
            String section = e.bean().promptSection();
            if (section == null || section.isBlank()) {
                names.add(e.name());
            } else {
                sections.add(section.strip());
            }
        }
        // 模板末尾没有换行，段落之间用一个换行连接：和改造前 SYSTEM + "\n" + SYSTEM_RAG 一致
        String text = template.strip().replace(TOOL_LIST, String.join(" / ", names));
        return sections.isEmpty() ? text : text + "\n" + String.join("\n", sections);
    }

    private static String load(String classpath) {
        try (InputStream in = PromptComposer.class.getClassLoader().getResourceAsStream(classpath)) {
            if (in == null) {
                // 提示词缺失属于打包错误，必须在启动期就炸：静默用空提示等于让模型自由发挥
                throw new IllegalStateException("提示词文件不存在：" + classpath);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取提示词失败：" + classpath, e);
        }
    }
}
