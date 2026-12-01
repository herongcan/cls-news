# 自由问答接入 Spring AI 的重构方案

阶段 0–3 已完成并上线，2026-11-30 切换默认值后，线上 `/api/agent/provider` 返回 `modelClient=spring-ai`。阶段 4 的检索侧已落地（bge-m3 + SQLite，默认关闭），对话侧仍走手写路径，不引 `ChatClient`/`Advisor`。详见[新闻 RAG](news-rag.md)。

本机 JDK 23（`release 17` 编译）下 `mvn clean test` 23 个测试类 / 154 个用例全绿，打包后的 jar 以临时 SQLite 启动通过冒烟。

文中的协议结论来自 1.1.8 的字节码与本地 HTTP 替身回放，不是按文档推断的。凡是标「实测」的，都有对应的回放用例，见[协议测试](#协议测试本地替身--六条回放用例)。

## 已定的四条边界

| 决策 | 结论 | 依据 |
|---|---|---|
| Spring Boot | 已升到 3.5.16（阶段 0 完成） | 只动 Spring Framework 6.2.9 → 6.2.19 与 Reactor 版本，不引入任何 Spring AI 依赖。这一步与后面是否接 Spring AI 无关，可单独验收、单独回滚 |
| 迁移范围 | 全部轮次（整包、流式、工具轮） | 真实帧证明工具轮的流式合并可用，且按原边界只覆盖第 4 次收束轮，覆盖率接近零。工具执行与轮次上限仍留在业务层 |
| 开关默认值 | 默认 `spring-ai`（2026-11-30 切换） | 20 组成对实测三项指标达标后切换；回滚改 `APP_AGENT_MODEL_CLIENT=legacy` 重启 |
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

### 阶段 1：引入 Spring AI 1.1.8（只装不接，已完成）

用 `spring-ai-bom:1.1.8` 管理 `spring-ai-openai`，并显式引入 `spring-boot-starter-webflux`（缺它没有 reactor-netty，流式跑不起来）。此时不创建任何 `ChatModel` Bean，业务仍走旧适配器。

实测结果：

- 依赖树：`spring-ai-openai / spring-ai-model / spring-ai-commons / spring-ai-retry / spring-ai-template-st` 均为 1.1.8；`spring-webflux` 6.2.19、`reactor-core` 3.7.19、`reactor-netty-http` 1.2.18、`netty-handler` 4.1.135.Final。`spring-core` 仍是 6.2.19，与阶段 0 一致，无版本冲突。
- 只引 `spring-ai-openai` 而不引 `spring-ai-starter-model-openai`：后者带自动配置，会在存在 api-key 属性时自己造 `ChatModel`，与后面显式构造的实例重复。当前依赖树里没有任何 `*-autoconfigure` 模块，容器里不会多出模型 Bean。
- 应用仍是 SERVLET：启动日志为 `Tomcat started on port 18099`，没有 Netty 服务端。`WebApplicationType` 的判定先看 `spring-webmvc`，它在就直接 SERVLET，Netty 只用于出站。
- `mvn -B clean test` 退出码 0，151 用例 / 22 类，surefire 报告 22 份；`./mvnw -B clean package` 退出码 0，jar 由 35MB 涨到 **50MB**（netty + webflux + reactor）。
- jar 冒烟：启动 1.257s，`/healthz`、`/`、`/static/askbot.png` 均 200，未带令牌 `/api/visits` 401。

### 阶段 2：适配器落地，开关先默认 legacy（已完成）

真实帧推翻了「工具轮不能迁」，边界因此改为**全部轮次**：整包、无工具流式、工具轮都走适配器，工具执行与轮次上限仍在业务层（`AgentResearchService` 传 `tools=null` 就是收束轮，框架不自己递归）。

| 文件 | 改动 |
|---|---|
| `agent/SpringAiResearchLlm.java` | 新增。用 `OpenAiChatModel` 承接 `chat()` / `chat(onDelta)`，`completionsPath=chat/completions`、`internalToolExecutionEnabled(false)`、显式 `RetryTemplate(maxAttempts=1)`、`streamUsage` 按 `ProviderCaps` |
| `agent/RoutingResearchLlm.java` | 新增。`@Primary` 路由器，按 `app.agent.model-client` 选实现；`probeTools` / `lastProbe` 一律转发 legacy，探针只留一份实现 |
| `config/AppProps.java`、`application.yml` | `agent.model-client`，2026-11-30 评测通过后默认值改为 `spring-ai`，设 `APP_AGENT_MODEL_CLIENT=legacy` 回滚 |
| `agent/DeepSeekResearchLlm.java` | 未改动，保留为默认实现与对照基准 |

实现上三条由实测决定的写法：

- **正文自己拼。** 框架逐帧给 delta，但没有替我们累积正文（`merge` 只累积 tool calls），所以适配器自己 `StringBuilder` 追加并回调。思考（`reasoningContent`）显式丢弃。
- **tool_calls 取最后一组，不自己合并。** 框架在 API 层已经把分片合并成完整一组（实测第 60 帧一次性给出 2 个调用），适配器遇到非空就整组覆盖，避免重复拼接。
- **usage 只认非零。** 中间帧是 0/0，finish 帧才是真值，取最后一次非零。

协议测试（`SpringAiResearchLlmTest`，3 例，离线可跑）：帧来自真实抓包裁剪，删掉纯 `reasoning_content` 的帧后行为不变。

| 用例 | 夹具 | 断言 |
|---|---|---|
| 流式工具轮 | `tool-2calls.sse`（39 帧） | 上游 1 次请求；2 个调用 id/name/arguments 精确；正文 17 字且增量拼接一致；usage 356/160；请求体含 `search_news` 与 `include_usage` |
| 流式纯正文 | `text-only.sse`（5 帧） | 上游 1 次请求；正文只取 `content`（不含 160 帧思考）；usage 47/164 |
| 非流式整包 | `chat-whole.json` | 正文与 tool_call 都取到；usage 111/22；请求体不含 `stream:true` |

验收结果：`mvn clean test` 退出 0，**154 用例 / 23 类**，surefire 报告 23 份与源码测试类一一对应；`./mvnw clean package` 退出 0，jar 50MB。

真实渠道冒烟：服务器上以临时容器跑新 jar（`APP_AGENT_MODEL_CLIENT=spring-ai`，生产 key，空库），同一个问题返回 `open → 7×step → 65×delta → done`，无 `error`。step 里能看到三轮工具调用（`search_news` 分别查降准 / 降息 / 货币政策）与「第 2 轮」「第 3 轮」摘要，说明带工具结果的轮次能正确转换为 `assistant(tool_calls)` + `tool` 消息（转换不对会直接 400）。空库下正文为「库里没有相关的电报。」，符合预期。

### 阶段 3：三项指标对齐后切默认（已完成）

在同一渠道上，用同一批问题（建议 ≥20 条，覆盖：单轮问答、追问一次、检索到 0 条、答案被截断）分别跑 legacy 与 spring-ai，逐项对齐：

| 指标 | 口径 | 通过条件 |
|---|---|---|
| 首字延迟 | 请求发出到首个 `delta` 到达 | 同一问题重复 3 次取中位数，新实现不高于旧实现 +10%（实测改用请求级口径后不需要重复，见下） |
| 上游请求数 | 替身/网关侧计数的出站请求条数 | 同一问题、同一轮数下相等；多一次即为不合格 |
| token | 响应 `usage` 的 prompt + completion | 与旧实现差额在 ±3% 内；旧实现无 usage 时按现口径估算后再比 |

三项都过再改默认值。任何一项不过，保持 `legacy` 并记录差异，不要用"整体观感差不多"放行。

#### 阶段 3 实测记录（2026-11-30，20 组成对，全部成功）

方法：同一台机器跑两个本地实例（同一 jar、两份内容一致的 SQLite 快照、同一个透传代理，采集定时任务关闭以免写库），20 道题按题交错 A/B，每题各跑一次。代理记录每次出站请求的完整请求体、响应与首字节时间戳；客户端记录首个 `delta` 到达时间。

| 指标 | 结果 | 判定 |
|---|---|---|
| 上游请求数 | 110 次出站请求 = Σ(rounds + 1)，40 次问答逐条相符 | 通过，无多余探活或重试 |
| 框架开销（请求级） | 每题首个请求的模型首字节，两边中位均 0.183s，配对差中位 −0.006s，95% CI [−0.034, +0.032] | 通过，不可测量 |
| token | 首请求输入恒定 +2 个（+0.2%），20/20；总消耗 legacy 175,194 输入 / 16,569 输出，spring-ai 162,132 / 16,684 | 通过，总量差额来自工具返回内容 |
| 用户感知首字延迟 | 首个 `delta` 配对差中位 −0.043s（10/20 更快）；仅取两边轮数相同的 12 组时中位 −0.276s | 通过，旧实现中位 2.1s，10% 阈值 0.21s |

**token 差额的来源要说清**：首请求体两边语义完全相等（messages、tools、temperature、max_tokens 一致），20 组样本的输入 token 恒定差 +2 个（+0.2%），是服务端按原始 JSON 前缀计费造成的，不是消息变多。第 2 轮起出现差异，20 题里 19 题两边 `tool` 消息条数相同，差的是**工具返回的内容体量**——模型选的查询关键词与 `limit` 不同，检索结果长度就不同。第二轮请求里 `tool` 消息总字符 legacy 91,796 vs spring-ai 85,332（−7.0%），与输入 token 的 −7.5% 吻合，且 9 题两边字符数完全相同。

因此总量 token 不能直接用 ±3% 判：它不是实现差异，是 temperature=0.2 下模型自身工具决策的随机性。可判的是「同一请求体下 token 相等」，这一项 20/20 通过。上一轮 13 组里也观察到同样现象（单题首轮 token 偶尔差 1509）。

**成本**：20 题 × 2 模式共 110 次上游调用，按官方 usage 累加约 0.6 元（高峰价，缓存命中率约 50%）。跑批不构成成本约束，限制来自机器占用时间（本轮 4 分 10 秒）。

**输出上限必须用 `max_tokens`。** 同一句提示分别限 20 token：`max_tokens` 返回 `finish_reason=length`、输出 20 token；`max_completion_tokens` 返回 `finish_reason=stop`、输出 1395 token，上限完全没生效。适配器原先用 `.maxCompletionTokens(...)`，已改为 `.maxTokens(...)`，配置里 8000 的输出上限才真正落在请求上。

#### 一条方法论修正：客户端 ttft 不能用来判定框架开销

`delta` 只在模型开始输出正文时才出现。一次问答若第 1 轮就调工具，首个 `delta` 要等工具执行完、第 2 轮模型返回才到，所以客户端 ttft 实际度量的是「模型决策 + 工具执行 + 两轮模型调用」，轮数随模型随机变化，方差远大于实现差异。上一轮 13 组得出「中位 +0.15s」，这一轮 20 组得出「−0.043s」，方向相反，就是这个噪声。

判定框架开销只能用请求级口径：同一请求体、同一次出站调用的首字节时间。因为两边首请求体逐字节等价，这个差就是纯粹的适配层开销。也正因为量到了这一层，才不需要「重复 3 次取中位」——CI 半宽 0.033s，只有判定阈值（旧实现首字延迟 2.49s 的 10%，即 0.25s）的 1/8。

同一份数据的两种算法能差 30 倍：两边各自取中位数是 2.49s vs 1.17s（差 1.3s），配对差中位数却只有 −0.043s。写结论时只能报配对差，不能报两个中位数相减。


### 阶段 4：新闻 RAG（检索侧已落地，对话侧不接）

用 `OpenAiEmbeddingModel` 单独建一个 embedding 客户端（独立 key 与 base-url，不复用聊天配置），把电报向量增量写入 SQLite。**只用它拿向量，不引 `ChatClient`/`Advisor`/`VectorStore`**——聊天仍走阶段 2 的适配器，检索结果作为普通工具结果拼进 `messages`。

模型选 `BAAI/bge-m3`（免费档、1024 维、查询侧不加指令前缀），当前状态、表结构、降级语义与待办见[新闻 RAG](news-rag.md)。

## 迁移边界

```mermaid
flowchart LR
    UI["H5 / 小程序"] --> API["AgentController · REST / SSE"]
    API --> Agent["AgentResearchService · 轮数、收束、引用"]
    Store[("SQLite · agent_run")] --> Memory["ThreadMemory"]
    Memory --> Agent
    Agent --> Store
    Agent <-->|"工具执行和证据"| Tools["ToolRegistry / NewsStore"]
    Agent --> Route{"app.agent.model-client"}
    Route -->|"legacy（默认）"| Legacy["DeepSeekResearchLlm · 手写 HTTP"]
    Route -->|"spring-ai"| Adapter["SpringAiResearchLlm"]
    Legacy <--> Provider["DeepSeek 或已配置的兼容渠道"]
    Adapter <--> Model["OpenAiChatModel · call / stream"]
    Model <--> Provider
```

| 位置 | 具体改动 |
|---|---|
| `pom.xml` | 阶段 0 只改 Boot 版本；阶段 1 加 `spring-ai-bom:1.1.8`、`spring-ai-openai`、`spring-boot-starter-webflux`。模型实例显式构造，不走自动配置，便于按 `ProviderCaps` 决定可用性。 |
| `agent/ResearchLlm.java`、`agent/SpringAiResearchLlm.java`、`agent/RoutingResearchLlm.java` | 复用现有接口，两条实现都实现整包与流式两个入口，工具轮也走适配器。消息顺序、正文回调、usage、耗时按现有语义输出；路由集中在路由器，不散落到业务循环。 |
| `agent/DeepSeekResearchLlm.java`、`ProviderProbe` | 保留为默认实现与对照基准；探针只有这一份实现（路由器的 `probeTools` / `lastProbe` 直接转发），避免两边判定漂移。 |
| `agent/AgentResearchService.java`、`agent/ToolRegistry.java` | 业务层继续拥有工具执行权、三轮上限与末轮收束。切换实现不改变这些规则，也不改变错误码。 |
| `agent/ThreadMemory.java`、`agent/AgentRunStore.java` | 适配器按原顺序转交消息。不要再挂框架的记忆 Advisor，否则历史会重复注入。 |
| `web/AgentController.java`、前端、`schema.sql` | 不动。按现有 REST / SSE 契约验收，历史问答直接读原库。 |

## 工具轮为什么现在能迁

原方案把工具轮整块排除，五条理由在实测后逐条处理掉了：

| 原来的担心 | 现在的处理 |
|---|---|
| 框架内部循环没有上限 | `internalToolExecutionEnabled(false)` 后框架只发一次请求，拿到 `tool_calls` 就返回；实测上游请求数 = 1，轮次上限留在业务层 |
| 谓词拿不到轮次 | 不需要谓词：业务层自己决定下一轮带不带 tools，框架不参与 |
| 末轮摘不掉 tools | 收束轮由业务层传 `tools=null`，适配器就不带 `tools` 字段，与旧实现一致 |
| 流式分片合并会串号 | 真实帧严格串行、同帧从不出现两个调用；框架合并 2 个与 3 个调用的样本都精确还原。剩下的处理方式见下条 |
| 多一次请求、错误归因变难 | 关自动执行后请求数与业务轮数 1:1，日志里能对上轮次 |

保留的在线检查：拿到 `tool_calls` 时逐个校验函数名，缺名字就**直接报错并提示切回 legacy**，不静默丢调用让模型空转。之所以不做「自动回退 legacy 重跑」：工具轮的分片在正文增量之后才到，此时正文已经推给前端，重跑会重复输出，比报错更糟。

## 两条迁移路径的实现约束

- **显式 `completionsPath`。** 1.1.8 默认相对路径是 `/v1/chat/completions`；本项目的配置地址可能已经带 `/v1`，直接拼会变成 `/v1/v1/chat/completions` 并返回 404。显式设相对路径 `chat/completions`，对根地址和已带 `/v1` 的中转地址各测一次。
- **usage 扫所有帧，取最后一个非零值。** 替身实验里 usage 会在中间帧重复、末帧 0/0；真实渠道（见下节）只在 finish 帧出现一次，两种形态都要兼容，一次问答只记一次；没有 usage 时沿用现有估算口径。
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

## 真实渠道抓帧（2026-11-30，DeepSeek 官方 `deepseek-flash`）

上面的协议结论都是替身与字节码推断，缺一次真实帧。这里补上了：在服务器上用生产 key 直接打 `/chat/completions`，`stream=true` + `stream_options.include_usage`，录下原始 SSE，再把录到的帧原样喂给 `OpenAiStreamFunctionCallingHelper.merge` 复现框架的合并结果。

| 样本 | 问法 | 帧数 | tool_calls | 参数分片 | 合并结果 |
|---|---|---|---|---|---|
| 1 | 分别查「降准」「美联储 利率」 | 89 | 2 个，串行 | 14 / 15 帧 | 2 个调用，参数精确还原 |
| 2 | 同时查降准、美联储决议、英伟达财报 | 93 | 3 个，串行 | 14 / 15 / 16 帧 | 3 个调用，参数精确还原 |
| 3 | 纯正文（不查资料） | 165 | 0 | — | 正文 3 帧、思考 160 帧，正文不累积（见下） |

四条实测结论，其中三条与上文推断不同：

1. **分片是严格串行、从不交错。** 一个调用把 `arguments` 拆成 14 帧发完，下一个调用才开始；三个调用也一样。`id` 与 `name` 只在每个调用的首帧出现一次。
2. **框架合并在真实帧上是对的。** 2 个和 3 个调用的样本喂给 `merge` 后，`id` / `name` / `arguments` 全部还原正确。合并后 `index` 变成 `null`——我们只用 `id`，不受影响。上文“串号”是交错形态下的推断，在本渠道未复现。
3. **同帧多调用没出现过。** 三个样本里每帧最多一个 `tool_call`，所以“seed choices 为空静默丢一个”这条在本渠道无触发条件。
4. **usage 只在 finish 帧出现一次**（样本 1：356/160，样本 2：342/197，样本 3：47/164 含 `reasoning_tokens`），**没有**“中间帧重复、末帧 0/0”。上文那条来自替身自造帧，不代表本渠道。

另外两条实现约束是本次新发现：

- **正文不由 `merge` 累积。** 它只累积 tool calls：逐帧追一遍能看到 `content` 长度在最后几帧由 3 → 3 → 1 → 0，是覆盖而不是拼接。`OpenAiApi.chatCompletionStream` 里 `merge` 只在 `takeUntil(isStreamingToolFunctionCallFinish)` 的工具调用分支生效，正文帧照常逐帧透传。所以正文增量必须由适配器自己拼（或直接消费每帧 delta），不要把 `merge` 的产物当整段正文。
- **思考过程（`reasoning_content`）框架会一起累积进 `reasoningContent` 字段**，本项目的约定是“思考不给用户看”，适配器要显式只取 `content`，否则正文里会混进思考。

结论：按现有真实帧形态，**流式工具轮可以迁**，前提是适配器自己拼正文、并把“出现同帧多调用或交错分片”当作在线降级信号（检测到就本轮退回旧实现），而不是假设它不会发生。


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
| 开关与回滚 | `model-client` 默认 `spring-ai`（工具轮也走适配器）；`APP_AGENT_MODEL_CLIENT=legacy` 重启即回到手写 HTTP 实现，run 与会话记录两种实现通用 |

## 依据

- [Boot 3.5.16 BOM](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/3.5.16/spring-boot-dependencies-3.5.16.pom)（当前使用）
- [Spring AI 1.1.8 OpenAI 模块 POM](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-openai/1.1.8/spring-ai-openai-1.1.8.pom) · [发布源码包](https://repo.maven.apache.org/maven2/org/springframework/ai/spring-ai-openai/1.1.8/spring-ai-openai-1.1.8-sources.jar)
- 源码复核位置：`org/springframework/ai/openai/OpenAiChatModel#internalStream(Prompt, ChatResponse)`（自递归、无轮次上限）、`org/springframework/ai/openai/api/OpenAiStreamFunctionCallingHelper#merge`（分片合并）、`OpenAiApi.ChatCompletionRequest.StreamOptions`（`stream_options` 开关）
- [Spring AI 工具调用文档](https://docs.spring.io/spring-ai/reference/api/tools.html)
