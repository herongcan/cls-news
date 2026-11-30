# 自由问答（research）：从提问到带引用的回答

模型自己决定「查什么、查几轮」，最后给一段带 `[[id]]` 引用的回答；同一会话的追问带上历史。

- 编排：`agent/AgentResearchService.java`
- 模型接口：`agent/ResearchLlm.java`，实现 `agent/DeepSeekResearchLlm.java`
- 工具：`agent/ToolRegistry.java`
- 会话摘要：`agent/ThreadMemory.java`
- 落库：`agent/AgentRunStore.java`（表 `agent_run`）
- 入口：`web/AgentController.java`，前端 `web/src/components/AgentChat.vue`

## 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/agent/research` | 同步：等完整回答后一次性返回 |
| POST | `/api/agent/research/stream` | SSE：`open` / `step` / `delta` / `error` / `done` |
| GET | `/api/agent/threads?limit=20` | 历史会话列表（`limit` 上限 50，按账号过滤） |
| GET | `/api/agent/threads/{id}` | 正序还原一个会话的问答对 |
| GET | `/api/agent/provider` | 供应商能力 + 是否 `researchReady` + 上次探针结果 |
| POST | `/api/agent/provider/probe` | 主动探一次工具调用能力（花一次模型调用，仅 `rw` 可调） |

请求体：`{"question": "...", "threadId": "..."}`，`threadId` 留空则由后端签发新会话。

SSE 的 `delta` 是**回答正文**增量，`step` 是已完成步骤快照。两者不能合并成一个事件：正文是产物、会被回调上百次，步骤是过程、每步一行。

## 主循环（`AgentResearchService#ask`）

```
0..3 轮：chat(带工具) → 要工具就执行并回灌结果 → 下一轮
最后一轮（round==3）：不传工具，并追加 FORCE_ANSWER 提示
仍空正文 → 再逼一次（无工具，FORCE_ANSWER_HARD）
```

四条安全网，缺一条都会烧钱：

1. **轮数上限** `MAX_TOOL_ROUNDS = 3`。最后一轮**连工具都不传** —— 只要还带着工具，模型会把「再查一次」当成合法下一步，正文继续是空的。
2. **无进展检测**：连续 2 轮「没调工具、也没给正文」就中止（`stalls >= 2`），再喂只会烧 token。
3. **收束兜底**：最后一次带工具的调用仍空手时，用更硬的措辞再要一次纯正文（「模型把 tool_calls 当正文回」是真实出现过的形态）。
4. **引用白名单**：模型只能引用工具**真的返回过**的 id。正文里 `[[id]]` 的 id 不在白名单就被剥掉，`Steps.citeLike(有效数, 剥掉数)` 会把结果记进步骤列表。

问题长度上限 `MAX_QUESTION = 500`，超了直接截断。

## 工具（`ToolRegistry`）

| 名称 | 参数 | 用途 |
|---|---|---|
| `latest_news` | `limit`（默认 8，上限 30） | 最新电报，按发布时间倒序 |
| `search_news` | `q`（必填）、`limit`、`before`（游标） | 关键词搜标题与正文，可翻页 |
| `get_news` | `id`（必填） | 单条完整正文 + 已有分析结论 |
| `news_stats` | 无 | 总条数 / 待分析积压 / 已分析数 |
| `find_related_news` | `query`（必填）、`from`、`to`、`limit`（默认 5，上限 10） | 语义检索：关键词 + 向量召回后 RRF 融合。**仅 `app.rag.search-enabled=true` 时出现在 schema 里** |

单次工具返回被截到 `MAX_CHARS = 8000`，单条正文 `TEXT_CHARS = 600`。截断是为了让「查 3 次」也塞得进上下文。

工具执行抛异常时不中断：错误文本回灌给模型，让它自己改参数重试。

**`find_related_news` 的边界**：它是第 5 个工具，开关关闭时 schema 只有 4 个，上游请求体与接 RAG 前逐字节一致。分工是硬的——精确实体（公司名、代码、连续刷新同一模板的消息）走 `search_news` 的 `LIKE`；语义工具只负责「说不出确切关键词」的召回。原因是 RRF 会让两路都命中的旧条目压过单路命中的新条目（见 `news-rag.md` 的实测记录），用在精确实体上反而比 `LIKE` 差。它不接 `keyword` 参数，就是为了逼模型在两种意图之间选一个。

**弱候选提示**：最高余弦低于 0.60 时，工具返回开头会写「只是语义相近、未确认与问题相关；材料不足就直接说库里没有依据」。稠密检索对库里没有的问题也会返回 5 条（实测无答案组 0/6 返回空），所以「有没有依据」只能由模型按这句提示判断，检索层不承诺返回空。

**提示词跟着开关走**：`search-enabled` 打开时，system 末尾追加 `SYSTEM_RAG`（规则 7 说明工具分工，规则 8 要求「看相关性而不是看有没有检索结果」）。只加规则不换阈值——实测无答案组在加规则前 0/6 弃答、加规则后 6/6，说明这是提示词问题而不是检索阈值问题。开关关闭时提示词与工具 schema 都回到 4 个工具的状态。

**引用格式容错**：模型偶尔把工具返回的行首 `#` 带进标记，写成 `[[#12]]`。`ResearchAnswer` 两种都认，并归一成 `[[12]]` 再算白名单，否则这类引用会被当成编造剥掉。

## 会话记忆（`ThreadMemory`）：确定性摘要，不额外调模型

| 常量 | 值 | 含义 |
|---|---|---|
| `KEEP` | 4 | 最近 4 轮详留（问题 + 结论首句 + 引用） |
| `MAX_CHARS` | 900 | 整段上限，约 600 token |
| `Q_CHARS` / `A_CHARS` | 60 / 90 | 单轮问题、结论的截断长度 |
| `FOLD_LIST` | 8 | 更早的轮次只列问题，最多 8 条 |
| `FOLD_Q_CHARS` | 12 | 折叠区问题截断长度 |
| `REFS_PER_TURN` | 4 | 每轮最多列 4 个引用 id，超出写「等 N 条」 |

几条不能动的细节：

- **只取结论第一句**（中文句号/问号/叹号/换行切；分号不切，「先给结论；再给支撑」很常见）。
- **预算是从最近往前试算**，用完就停 —— 宁可少记一轮，也不能让记忆挤掉检索结果。
- **先算窗口再正序生成**：倒序收集会让引用 id 变成「第 2 轮的 id 排在第 1 轮前面」，模型读到的顺序和它自己的叙述顺序不一致时，指代更容易错。
- **`id` 必须 `> 0`**：0 是「无引用」占位值，渲染成「当时引用：0」会让模型以为库里真有一条 0 号电报。
- **历史引用 id 要并入本轮白名单**：不放行的话，「那第二条呢」即使答对也会被剥成零引用。
- **`parent_run_id` 必须在插入本轮之前取**，否则指向自己。

摘要拼在同一条 system 消息末尾（连续多条 system 在部分渠道上会被合并或报错），并明确写「它是背景，不是材料」。

## 配额与权限

- 全站 `app.agent.daily-cap`（默认 100），游客 `app.agent.guest-daily-cap`（默认 5），**按当日 `succeeded` 行数计**；
- 游客（`guest`）**不能**调 research：一次多轮工具调用比单条分析贵一个数量级，演示用不到；
- 只读账号（`ro`）可以读 `/threads`（纯读、0 token），不能发起问答；
- 超限抛 `429 CAPPED`。

## 失败码

| code | HTTP | 触发 |
|---|---|---|
| `DISABLED` | 503 | `app.agent.enabled=false` |
| `NOT_READY` | 503 | 没有可用 key |
| `PROVIDER_NO_TOOLS` | 503 | 供应商 capability 里 `supportsTools=false` |
| `NO_QUESTION` | 400 | 问题为空 |
| `CAPPED` | 429 | 全站或账号额度用完 |
| `EMPTY_ANSWER` | 502 | 连强制作答都空，run 记为 failed |
| `MODEL_ERROR` | 502 | 模型调用异常 |

失败与拒答都**不产生 `succeeded` 行**，所以天然不扣次数。

## 落库

`agent_run` 一行一次问答：`kind='research'`、`thread_id`、`parent_run_id`、`question`、`answer_json`、`citations_json`、`steps_json`、`tokens_in/out`、`latency_ms`、`status`。

`resetStuck()` 在服务构造时调一次，把重启前遗留的 `running` 行复位 —— 少了这一步，容器被 kill 后那行会永久锁住。

## 验证

- `mvn -q clean test` 应全绿（现 22 个类 / 151 用例）；
- 手工：用真 key 起服务，连问两轮（第二轮用「那第二条」这类指代），看第二轮是否复用了上一轮的引用 id。
