# 自由问答接入 Spring AI 的重构方案

状态：阶段 0 已完成（Boot 已升到 3.5.16），阶段 1 起待实施。

本机 JDK 23（`release 17` 编译）下 `mvn clean test` 22 个测试类 / 151 个用例全绿，打包后的 jar 以临时 SQLite 启动通过冒烟。

文中的协议结论来自 1.1.8 的字节码与本地 HTTP 替身回放，不是按文档推断的。凡是标「实测」的，都有对应的回放用例，见[协议测试](#协议测试本地替身--六条回放用例)。

## 已定的四条边界

| 决策 | 结论 | 依据 |
|---|---|---|
| Spring Boot | 已升到 3.5.16（阶段 0 完成） | 只动 Spring Framework 6.2.9 → 6.2.19 与 Reactor 版本，不引入任何 Spring AI 依赖。这一步与后面是否接 Spring AI 无关，可单独验收、单独回滚 |
| 迁移范围 | 只迁「整包响应」和「无工具流式轮」 | 工具调用轮依赖业务层持有的轮次上限与末轮收束，框架这两件事都做不到（见[为什么不迁工具轮](#为什么不迁工具轮)） |
| 开关默认值 | 默认 `legacy` | 新实现先只承接可对照的流量，用真实渠道对齐首字延迟、上游请求数、token 三项后再改默认 |
| 协议测试 | 本地替身固定帧，六条回放用例 | 同一套断言对旧实现与新实现各跑一遍，禁网可重复 |

## 实施顺序

### 阶段 0：Boot 3.5.4 → 3.5.16（已完成）

只改 `pom.xml` 的 parent 版本，不加任何 `spring-ai-*` 依赖。这一步的价值在于把「框架版本变更」和「模型客户端重写」两个变量拆开：Boot 出了问题，回退只需改一行。

实测结果：

- 依赖解析：`spring-core` 6.2.9 → **6.2.19**，`surefire` 由 Boot 管理升至 3.5.6；项目未引 webflux，`reactor-core` 不在依赖树里。
- `mvn -B clean test` 退出码 0，`Tests run: 151, Failures: 0, Errors: 0`，surefire 报告 22 份，与 `src/test/java` 的 22 个 `*Test.java` 一一对应，无历史残留。
- `-DskipTests package` 产出 `target/cls-news-0.1.0.jar`（35MB）；以 `DB_PATH` 指向临时库、端口 18099 启动耗时 1.26s，`/healthz`、`/`、`/static/askbot.png` 均 200，未带令牌访问 `/api/visits`、`/api/news` 均 401。
- 无 key 时三条 `LlmKey` / 分析 / research 的 ERROR 日志与升级前一致，采集照常，属既有的「降级但不阻塞启动」语义，不是新回归。

- 回滚：改回 3.5.4，无数据与配置变更。

### 阶段 1：引入 Spring AI 1.1.8（只装不接）

用 `spring-ai-bom:1.1.8` 管理 `spring-ai-openai`，并显式引入 `spring-boot-starter-webflux`（缺它没有 reactor-netty，流式跑不起来）。此时不创建任何 `ChatModel` Bean，业务仍走旧适配器。用依赖树确认最终解析的 Spring 组件版本与阶段 0 一致，无 key 时采集与启动照常可用。

### 阶段 2：只迁两条路径，开关默认 legacy

| 路径 | 是否迁移 | 说明 |
|---|---|---|
| 整包响应（无工具） | 迁 | `call` 一次请求，返回完整 `Turn`，最容易对照 |
| 流式正文（无工具） | 迁 | 只转发正文增量，结束后产出完整 `Turn` |
| 工具调用轮（整包） | 不迁 | 轮次上限、末轮摘 tools 由业务层掌控，框架无对应能力 |
| 工具调用轮（流式） | 不迁 | 另有分片合并串号风险，见下节 |

路由在 `ResearchLlm` 的实现选择处做一次判断，不散落到业务循环里：带工具或带工具结果的请求一律走 `DeepSeekResearchLlm`，其余按 `app.agent.model-client` 取值选实现。

### 阶段 3：三项指标对齐后切默认

在同一渠道上，用同一批问题（建议 ≥20 条，覆盖：单轮问答、追问一次、检索到 0 条、答案被截断）分别跑 legacy 与 spring-ai，逐项对齐：

| 指标 | 口径 | 通过条件 |
|---|---|---|
| 首字延迟 | 请求发出到首个 `delta` 到达 | 同一问题重复 3 次取中位数，新实现不高于旧实现 +10% |
| 上游请求数 | 替身/网关侧计数的出站请求条数 | 同一问题、同一轮数下相等；多一次即为不合格 |
| token | 响应 `usage` 的 prompt + completion | 与旧实现差额在 ±3% 内；旧实现无 usage 时按现口径估算后再比 |

三项都过再改默认值。任何一项不过，保持 `legacy` 并记录差异，不要用"整体观感差不多"放行。

### 阶段 4：新闻 RAG（另议）

DeepSeek 没有 embeddings 接口（`POST /embeddings` 返回 400），向量化必须另选供应商，与本次聊天客户端迁移无耦合，因此放在最后单独评估。

## 迁移边界

```mermaid
flowchart LR
    UI["H5 / 小程序"] --> API["AgentController · REST / SSE"]
    API --> Agent["AgentResearchService · 轮数、收束、引用"]
    Store[("SQLite · agent_run")] --> Memory["ThreadMemory"]
    Memory --> Agent
    Agent --> Store
    Agent <-->|"工具执行和证据"| Tools["ToolRegistry / NewsStore"]
    Agent --> Route{"这一轮带工具吗"}
    Route -->|"带工具 / 工具结果"| Legacy["DeepSeekResearchLlm · 现状实现"]
    Route -->|"整包响应 · 无工具流式"| Adapter["SpringAiResearchLlm"]
    Legacy <--> Provider["DeepSeek 或已配置的兼容渠道"]
    Adapter <--> Model["OpenAiChatModel · call / stream"]
    Model <--> Provider
```

| 位置 | 具体改动 |
|---|---|
| `pom.xml` | 阶段 0 只改 Boot 版本；阶段 1 加 `spring-ai-bom:1.1.8`、`spring-ai-openai`、`spring-boot-starter-webflux`。模型实例显式构造，不走自动配置，便于按 `ProviderCaps` 决定可用性。 |
| `agent/ResearchLlm.java`、拟新增的 `agent/SpringAiResearchLlm.java` | 复用现有接口，只实现两个入口：无工具整包、无工具流式。带工具的请求直接抛给旧实现，不做兼容尝试。消息顺序、正文回调、usage、耗时按现有语义输出。 |
| `agent/DeepSeekResearchLlm.java`、`ProviderProbe` | 迁移期保留为工具轮与对照基准。把探针请求与结果判定提到两种实现共用处，保证无 key、请求失败、明确拒绝工具、只回正文、确实返回工具调用这几种结果仍可区分。 |
| `agent/AgentResearchService.java`、`agent/ToolRegistry.java` | 业务层继续拥有工具执行权、三轮上限与末轮收束。切换实现不改变这些规则，也不改变错误码。 |
| `agent/ThreadMemory.java`、`agent/AgentRunStore.java` | 适配器按原顺序转交消息。不要再挂框架的记忆 Advisor，否则历史会重复注入。 |
| `web/AgentController.java`、前端、`schema.sql` | 不动。按现有 REST / SSE 契约验收，历史问答直接读原库。 |

## 为什么不迁工具轮

1. **框架内部循环没有上限。** 1.1.8 里搜不到 `maxIterations` / `iterationCount` / `maxToolCalls` 之类的开关，`OpenAiChatModel.internalStream(Prompt, ChatResponse)` 无条件自递归，唯一退出条件是模型不再返回 `tool_calls`。把三轮上限交出去，等于把有界循环换成无界循环；`daily-cap` 按 run 计数，兜不住 token。
2. **谓词拿不到轮次。** `ToolExecutionEligibilityPredicate` 是 `BiPredicate<ChatOptions, ChatResponse>`，入参里没有轮次信息，判不出“这是第三轮”。
3. **末轮摘不掉 tools。** 递归调用复用同一份 options，收束轮想生成一个不带 `tools` 的请求，得另起一次调用，框架内部做不到。
4. **流式工具轮的分片合并有串号风险。** `OpenAiStreamFunctionCallingHelper.merge` 只保留最后一个 tool call：同帧两个调用会因 seed choices 为空而短路（不抛异常，静默丢一个），跨帧交错的参数则按到达顺序拼到最后一个调用上。现有实现用 `TreeMap<Integer>` 按 index 合并，是对的。
5. **多一次请求、多一层错误归因。** 全托管路径下，一次问答的上游请求数与业务轮数不再一一对应，日志里看不出某次超时属于哪一轮。

结论：能做到，但不划算。边界就停在“整包响应 + 无工具流式”。

## 两条迁移路径的实现约束

- **显式 `completionsPath`。** 1.1.8 默认相对路径是 `/v1/chat/completions`；本项目的配置地址可能已经带 `/v1`，直接拼会变成 `/v1/v1/chat/completions` 并返回 404。显式设相对路径 `chat/completions`，对根地址和已带 `/v1` 的中转地址各测一次。
- **usage 扫所有帧。** 实测 usage 在第 3、4 帧重复出现，最后一帧是 0/0。取最后一个非零值，且一次问答只记一次；没有 usage 时沿用现有估算口径。
- **显式传 `RetryTemplate`。** 默认 `maxAttempts=10`、退避 2s → 3min，一次 429 会被放大成十次调用并计费。按现有语义（不自动重试，交由业务层决定）传入。
- **`stream_options` 从首请求就不发。** `supports-stream-usage=false` 的渠道，旧实现是先发再回退；新实现直接 `streamUsage(false)`，省掉这一轮兼容重试，也避免替身上多出一次请求影响上游请求数比对。
- **超时与上限显式设置。** 连接超时沿用现有 5 秒，单次问答模型超时 60 秒，输出上限按现有配置；模型或密钥未就绪时采集与服务启动仍可用。

## 协议测试：本地替身 + 六条回放用例

测试里起一个本地 HTTP 替身，按用例返回写死的 JSON / SSE 帧，同时记录收到的路径、消息、工具与请求次数。六条用例先用旧实现跑出基线，新实现复用同一套断言：

| # | 用例 | 替身返回 | 断言 |
|---|---|---|---|
| 1 | 关掉框架自动执行工具 | 一帧 `tool_calls`（`search_news`） | 上游只收到 1 次请求；`tool_calls` 原样回传；工具由业务层执行一次 |
| 2 | 框架循环无上限 | 永远返回新的 `tool_calls` | 请求数持续增长（旧实现第 3 轮后收束、总数固定）。这条不修，就是“工具轮不迁”的依据 |
| 3 | 流式分片合并 | 同帧两个 `tool_call`；另一组为 A/B 参数跨帧交错 | 同帧场景不抛异常但只剩最后一个调用；交错场景旧实现按 index 正确还原，框架版本按到达顺序串号——出现该场景判失败并给明确错误码，不许猜 |
| 4 | 默认重试放大 | 一直返回 429 | 不显式传 `RetryTemplate` 时上游被调用 10 次；显式传入后为 1 次 |
| 5 | 地址拼接 | 记录请求路径 | baseUrl 已带 `/v1` 且未设 `completionsPath` 时路径为 `/v1/v1/chat/completions`（404）；显式相对路径后为 `/v1/chat/completions`（200） |
| 6 | usage 位置 | 中间帧带 usage，末帧为 0/0 | 取最后一个非零值，只记一次 |

用例 1、2 只对框架实现生效（旧实现没有“自动执行”概念），断言写成“行为契约”：新实现必须与旧实现的外发请求集合一致。用例需离线可跑，不依赖真实渠道与 key。

## 验收表

| 场景 | 可观察的通过条件 |
|---|---|
| 一轮返回两个工具请求 | 两个 ID 对应正确的工具名和参数，工具各执行一次；模型决策轮只有一个上游请求，下一轮由业务层明确发起 |
| 工具调用跨多个 SSE 帧、最后只有 usage | 名称与 arguments 能恢复；正文回调顺序正确；纯正文轮的最终文本与增量拼接一致；usage 只记一次 |
| 渠道拒绝 stream_options，或已发正文后断流 | 前者在未转发正文时最多兼容重试一次；后者不透明重发。超时、限流、认证错误不因 SDK 默认重试放大调用数 |
| 流式开关、空回答与三轮上限 | 关闭流式时整包返回；第三个工具轮之后走无工具收束；额外空正文兜底与最终失败码与当前实现一致 |
| 多轮追问、引用与旧数据 | 读取已有 thread 的成功历史、继承有效引用；工具结果与错误能回灌；持久化字段可由旧客户端读取 |
| 外部 API、配额与启动 | SSE 成功路径为 `open → step/delta → done`，失败发 `error`；开流前的权限、不可用、配额状态码符合现有契约；验证无 key 启动、禁止工具的渠道、探针结果、默认不触发付费探测 |
| 打包与部署 | JDK 17 跑后端全量测试并打包，以独立临时 SQLite 启动 fat jar，跑健康与鉴权冒烟；禁网协议测试可重复运行 |
| 开关与回滚 | `model-client` 默认 `legacy`；切成 `spring-ai` 后两条路径走新实现、工具轮仍走旧实现；改回 `legacy` 重启即恢复，run 与会话记录两种实现通用 |

## 依据

- [Boot 3.5.16 BOM](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/3.5.16/spring-boot-dependencies-3.5.16.pom)（当前使用）
- [Spring AI 1.1.8 OpenAI 模块 POM](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-openai/1.1.8/spring-ai-openai-1.1.8.pom) · [发布源码包](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-openai/1.1.8/spring-ai-openai-1.1.8-sources.jar)
- 源码复核位置：`org/springframework/ai/openai/OpenAiChatModel#internalStream(Prompt, ChatResponse)`（自递归、无轮次上限）、`org/springframework/ai/openai/api/OpenAiStreamFunctionCallingHelper#merge`（分片合并）、`OpenAiApi.ChatCompletionRequest.StreamOptions`（`stream_options` 开关）
- [Spring AI 工具调用文档](https://docs.spring.io/spring-ai/reference/api/tools.html)
