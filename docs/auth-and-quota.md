# 鉴权、角色权限与额度

一个请求能不能进来，由 `web/BasicAuthFilter.java` 决定；能花多少钱，由 `web/Roles.java` 与各 Service 里的配额检查决定。

## 凭证：只认 Bearer，Basic 只用来换票

| 情况 | 结果 |
|---|---|
| `Authorization: Bearer <access>` 且有效 | 放行，`role` / `user` 写进 request 属性 |
| Bearer 无效或过期 | `401 需要登录`（**不会**再回落到 Basic 分支） |
| Basic 打业务接口 | `401`，文案告诉你怎么改：「Basic 凭证只能用于 POST /api/auth/token…」 |
| 无凭证 | `401 需要登录` |
| 有凭证但角色不允许 | `403`，文案区分游客与只读账号 |

为什么要专门拒绝 Basic 直连：密码是长期凭证，一旦能直接用，登出、令牌旋转、过期这些作废手段全被绕过，令牌体系等于白做。老脚本沿用 `curl -u` 时会拿到那句可照做的提示。

### 完全放行的路径

| 类别 | 内容 |
|---|---|
| 放行路径 | `app.security.permit-paths`，默认 `/healthz`（**完全相等**匹配，不用 `startsWith`） |
| 页面 | `/`、`/index.html`、`/legacy.html` |
| 换票端点 | `POST /api/auth/token`、`/api/auth/refresh`、`/api/auth/logout` |
| 浏览器自取 | `/favicon.ico`、`/robots.txt`、`/apple-touch-icon*.png` |
| 静态资源 | `/assets/` 或 `/static/` 下且字符只含 `[A-Za-z0-9._/-]` |

**路径穿越一律拒**：URI 里出现 `..`、`//`、`;` 就不放行，哪怕它在白名单里。白名单用 `startsWith` 会放行 `/healthz/../api/status`，能不能挡住取决于 Tomcat 的规范化时机 —— 等于把安全交给别人的默认值。

## 三个角色

| 角色 | 含义 | 读 | 写 |
|---|---|---|---|
| `rw` | 可写账号（站主） | 全部 | 全部 |
| `guest` | 游客（密码写在登录页上） | 除 `/api/visits`、`/api/visits/logs` 外全部 | `POST /api/visit/ping`；`POST /api/news/{id}/analyze`（且 `force≠true`）；`POST /api/agent/research`、`/api/agent/research/stream` |
| `ro` | 只读账号 | 除 `/api/visits/logs` 外全部 | 只有 `POST /api/visit/ping` |

几点容易搞错：

- `guest` 能点单条分析，但**不能** `force=true` 强制重算 —— 重算绕过缓存、等于凭空多花钱。
- `guest` 能问答，但**不能**打 `POST /api/agent/provider/probe`：探针会真的请求一次上游、按次计费，只给运维。
- `guest` 看不到访客统计，是因为那是站主的运营数据，与演示无关。
- `ro` 能读 `/api/agent/threads`（纯读、0 token），但发起问答会 `403`：只读账号的定义就是不产生花费。
- `/api/rag/search` 对全部角色开放（2026-11-30 起）：每次检索要调一次 embedding，但闸门是 `SearchThrottle`（按账号算、拿不到账号按 IP），不是角色。仍是 `rw` 专属的只有 `/api/rag/index`（回填会批量烧额度）与 `/api/rag/state`（排查用），过滤器里写作 `RAG_OPS`。
- `guest` 的额度闸不在过滤器里。过滤器只回答「这个角色能不能碰这条路径」，真正的钱闸在 `AnalysisService` / `AgentResearchService` 的配额检查。

## 额度：三处独立计算

| 维度 | 配置项 | 默认 | 计量口径 |
|---|---|---|---|
| 单条分析（全站） | `app.analysis.daily-cap` | 300 | 当日 `analysis_call` 行数（`NewsStore.countCallsSince`） |
| 单条分析（游客） | `app.security.guest-daily-cap` | 10 | 同上，按 actor 再过滤一次；`0` 等于关闭游客分析 |
| 自由问答（全站） | `app.agent.daily-cap` | 100 | 当日 `agent_run` 中 `succeeded` 的行数 |
| 自由问答（游客） | `app.agent.guest-daily-cap` | 5 | 同上，按 actor 过滤；`0` 等于关闭游客问答 |
| 语义检索（账号） | `app.rag.search-per-minute` | 30 | 进程内固定分钟窗口，按账号计；游客按 IP（共用密码，按账号等于全站访客共享额度） |
| 语义检索（全站） | `app.rag.search-global-per-minute` | 120 | 同上，全站合计 |

- 超限返回 `429 CAPPED`，文案区分「全站上限」与「本账号上限」——游客看到「已达上限 300 条」会以为系统坏了。
- 问答只数 `succeeded`：失败、拒答、缓存命中都不产生新行，天然不扣次数。
- 分析走「原子认领」（`NewsStore.claimOne`），两个人同时点同一条只有一个拿到，另一个 `409 BUSY`。
- 语义检索是**分钟流量闸**而不是日额度：它不花钱（bge-m3 免费）但每次查询都占一次 embedding 的 RPM，日额度挡不住「一分钟刷两百次」。`0` 表示不限，本地调试时用。被个人额度拒掉的请求不占全站那一格。

## 换票与限流

`POST /api/auth/token` 用 Basic 换 access/refresh；`/refresh` 用 refresh 换新 access；`/logout` 作废。换票与登录各自有独立限流，规则见 `AuthTokenThrottleTest`、`LoginThrottleTest`。

访问日志里 `Bearer 令牌不被认可` 这条 WARN 是排查「莫名其妙要重新登录」的唯一线索：有它说明请求确实带了令牌、是服务端不认（被登出 / 换过库 / 签发它的进程已不在）；没有它而页面在弹重登，就是前端根本没把令牌发出来（本地存储被清）。两种情况修法完全不同。

## 验证

`src/test/java/com/herc/clsnews/web/AuthMatrixTest.java` 把上面这张矩阵逐格断言了一遍（含 `force=true` 被拒、跨角色访问 `/visits`、路径穿越）。改权限规则时必须同步改它，不要只改过滤器。
