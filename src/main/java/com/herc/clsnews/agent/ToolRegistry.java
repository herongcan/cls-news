package com.herc.clsnews.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.herc.clsnews.agent.tool.Citations;
import com.herc.clsnews.agent.tool.NewsTool;
import com.herc.clsnews.agent.tool.ToolResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工具注册表：把容器里的 {@link NewsTool} 变成一套可被模型调用、也可被业务循环执行的东西。
 *
 * <p>它只做四件事，而且每件都只有一个真相来源：
 * <ul>
 *   <li>发现：构造注入 {@code List<NewsTool>}，{@code @Order} 决定顺序，重名启动即失败</li>
 *   <li>声明：schema 由 {@code ToolCallback.getToolDefinition().inputSchema()} 生成，
 *       也就是注解里的名字/描述/参数 —— 不再手写 JSON，不存在"注解改了 schema 没改"</li>
 *   <li>执行：交给 {@code MethodToolCallback}，参数绑定与 required 校验由它负责</li>
 *   <li>旁路：引用白名单走 ToolContext，不在返回值里埋约定</li>
 * </ul>
 *
 * <p>对外的 schema 仍是 OpenAI function-tool 数组：两个模型客户端都按这个格式发送，
 * 换 SDK 只需要改客户端的转换，不用动工具。
 */
@Component
@Slf4j
public class ToolRegistry {

    private final ObjectMapper mapper;

    /** 注册顺序即 {@code @Order} 顺序：schema 顺序、提示词点名顺序、MCP 清单顺序都跟着它。 */
    private final List<Entry> entries;

    private final Map<String, Entry> byName;

    public ToolRegistry(List<NewsTool> tools, ObjectMapper mapper) {
        this.mapper = mapper;
        this.entries = new ArrayList<>(tools.size());
        this.byName = new LinkedHashMap<>(tools.size() * 2);

        for (NewsTool tool : tools) {
            for (ToolCallback cb : ToolCallbacks.from(tool)) {
                String name = cb.getToolDefinition().name();
                // 重名必须启动失败：静默覆盖会让某一个工具永远调不到，
                // 而模型只会看到"工具说不存在"，排查要翻到注册顺序上去
                if (byName.putIfAbsent(name, new Entry(name, cb, tool)) != null) {
                    throw new IllegalStateException("工具名重复：" + name);
                }
                entries.add(new Entry(name, cb, tool));
            }
        }
        log.info("工具注册 {} 个：{}", entries.size(),
                entries.stream().map(Entry::name).toList());
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** 注册顺序下的一串工具，供提示词编排按同一顺序点名。 */
    public List<Entry> entries() {
        return List.copyOf(entries);
    }

    /** OpenAI function-tool 数组，直接作为 ResearchLlm.chat 的 tools 参数。 */
    public JsonNode toolsSchema() {
        ArrayNode arr = mapper.createArrayNode();
        for (Entry e : entries) {
            ToolDefinition def = e.callback().getToolDefinition();
            ObjectNode f = arr.addObject();
            // OpenAI function-calling 的标准格式：type + function{name, description, parameters}
            f.put("type", "function");
            ObjectNode fn = f.putObject("function");
            fn.put("name", def.name());
            fn.put("description", def.description() == null ? "" : def.description());
            fn.set("parameters", parameters(def));
        }
        return arr;
    }

    /**
     * MCP {@code tools/list} 的返回形状：与 OpenAI 封装只差外面那一层 {@code type/function}。
     *
     * <p>同一份注解同时喂给两条路，避免 {@code tools/mcp/cls-mcp.mjs} 手抄第二份 schema ——
     * 抄的那份永远不会跟着注解一起改。只输出 {@link NewsTool#httpExposed()} 的工具，
     * 因为 MCP 进程只能走只读 HTTP。
     */
    public ArrayNode mcpTools() {
        ArrayNode arr = mapper.createArrayNode();
        for (Entry e : entries) {
            if (!e.bean().httpExposed()) {
                continue;
            }
            ToolDefinition def = e.callback().getToolDefinition();
            ObjectNode t = arr.addObject();
            t.put("name", def.name());
            t.put("description", def.description() == null ? "" : def.description());
            t.set("inputSchema", parameters(def));
            // 全是只读查询：这两条让客户端不必每次调用都弹一次确认
            ObjectNode ann = t.putObject("annotations");
            ann.put("readOnlyHint", true);
            ann.put("openWorldHint", false);
        }
        return arr;
    }

    private JsonNode parameters(ToolDefinition def) {
        String schema = def.inputSchema();
        if (schema == null || schema.isBlank()) {
            ObjectNode empty = mapper.createObjectNode();
            empty.put("type", "object");
            empty.putObject("properties");
            return empty;
        }
        try {
            JsonNode node = mapper.readTree(schema);
            if (node instanceof ObjectNode obj) {
                // 生成器会带上 $schema 与「空 required」。两者都是合法 JSON Schema，但对模型
                // 没有意义，而且和改造前的手写 schema 不一样 —— 部分中转渠道对未知关键字会直接 400。
                // 这里只做减法，不碰 properties / required 的内容
                obj.remove("$schema");
                if (!obj.has("properties")) {
                    // 没有参数的工具也要显式给出 properties：部分渠道对空 schema 会拒
                    obj.putObject("properties");
                }
                JsonNode required = obj.get("required");
                if (required != null && required.isArray() && required.isEmpty()) {
                    obj.remove("required");
                }
            }
            return node;
        } catch (Exception e) {
            // 注解生成的 schema 解析不了说明框架/版本出了问题，宁可启动期炸掉也不要发空 schema 给模型
            throw new IllegalStateException("工具 " + def.name() + " 的 schema 不是合法 JSON：" + schema, e);
        }
    }

    /**
     * 执行一次工具调用。
     *
     * <p>参数用原始 JSON 字符串传进来（和模型返回的 tool_calls 一致），解析在这里做：
     * 调用方只关心"名字 + 参数文本"，不关心绑定细节。
     */
    public ToolResult execute(String name, String argumentsJson) {
        Entry e = name == null ? null : byName.get(name);
        if (e == null) {
            throw new IllegalStateException("未知工具：" + name);
        }
        JsonNode args = parse(argumentsJson);

        Set<Long> cited = Citations.sink();
        ToolContext ctx = Citations.contextWith(cited);
        String text = e.callback().call(args.toString(), ctx);
        return new ToolResult(text, cited, e.bean().stepHint(args));
    }

    private JsonNode parse(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(argumentsJson);
        } catch (Exception e) {
            throw new IllegalStateException("工具参数不是合法 JSON：" + argumentsJson, e);
        }
    }

    /** 一个已注册工具的三张面孔：模型看到的名字、框架回调、以及业务侧的附加物（步骤条/提示词）。 */
    public record Entry(String name, ToolCallback callback, NewsTool bean) {
    }
}
