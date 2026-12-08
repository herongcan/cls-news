# cls-news ·实时资讯分析助手

抓财联社电报 → 存 SQLite → 网页 / 小程序看板 → DeepSeek 单条研判与自由问答。

一个 Spring Boot 进程 + 一个 SQLite 文件：采集、分析、问答、展示、访客统计全在一个 jar 里。  
前端是 uni-app（Vue 3 + TS），一套代码出 H5 与微信小程序。H5 构建产物打进 jar 的 `static/`，小程序单独构建。

线上入口 `https://news.herongcan.icu`（A 记录直连 ECS + Nginx + Let's Encrypt，粤ICP备2026197923号）。  
8080 只绑回环、不再对外；`http://8.136.19.57:8080` 已经不通了，别再拿它当退路。
库内存的是财联社全文，**只在内部分享，放公网必须开启鉴权**。

| 想做什么            | 看哪里                                              |
| --------------- | ------------------------------------------------ |
| 本地跑起来、改配置、用页面   | 本文件                                              |
| 了解系统架构、数据流和技术实现 | [架构与技术实现](docs/architecture.md) |
| 上线、换机器、日常运维     | [DEPLOY.md](DEPLOY.md)                           |
| 云主机备份 / 恢复 / 演练 | [deploy/cloud/README.md](deploy/cloud/README.md) |
| 判定规则、阈值与协议约定     | [docs/architecture.md](docs/architecture.md)     |

---

## 一、功能

| 能力   | 说明                                                  |
| ---- | --------------------------------------------------- |
| 采集   | 每 90 秒拉一轮电报，`item_id` 唯一索引去重，日增约 400 条              |
| 列表   | 首屏 10 条，触底翻页，30 秒静默增量（只往头部插，不打断滚动）                  |
| 搜索   | 默认语义搜索，融合关键词与向量召回。关键词模式按标题和正文匹配，支持翻页 |
| 板块标签 | 商品 → 港股 → 海外 → A股，按标题与正文词表判定，细则见 `docs/architecture.md` |
| 单条分析 | 点「分析」调 DeepSeek，返回方向（利好 / 利空 / 中性）、置信度、关联个股、理由      |
| 自由问答 | 模型用最新、关键词、单条、统计四个工具查库，开启语义检索后还可查相近电报，回答带新闻引用 |
| 会话历史 | 问答面板右上「历史」，可回放此前提问与回答                               |
| 访客统计 | 今日 / 累计人数、设备与小时分布（`rw` / `ro`）；IP / UA 明细仅 `rw`     |
| 三档账号 | 可写 `rw` / 游客 `guest` / 只读 `ro`，权限矩阵见下               |
| 双端   | H5 与微信小程序同源；域名已备案（2026-12-04），小程序后台可填服务器域名，业务域名另需放校验文件 |

---

## 二、快速开始

### 本机

```bash
cd cls-news
./run.sh          # 打开 http://localhost:8080
```

`run.sh` 固定 `JAVA_HOME=/opt/homebrew/opt/openjdk`（本机默认 java 是 1.8，Spring Boot 3 需要 17+）。  
换 JDK：`CLS_JAVA_HOME=/path/to/jdk17 ./run.sh`。

### 打包成 jar

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk
./mvnw -q package
java -jar target/cls-news-0.2.0.jar
```

统一用 `./mvnw`（仓库自带 Maven Wrapper 3.9.9），本地与 CI 用同一个 Maven 版本。

### Docker

```bash
cp .env.example .env && vim .env      # 填密码与 key
docker compose up -d                  # 默认只绑 127.0.0.1:8080
```

换端口 / 对外暴露：`HOST_PORT=18080 BIND_ADDR=0.0.0.0 docker compose up -d`  
（`BIND_ADDR=0.0.0.0` 时 `APP_AUTH` 必须为 `true`）。

### 前端（可选，只改页面时才需要）

```bash
cd web
npm install
npm run dev:h5        # http://localhost:5173，/api 由 vite 代理到 8080
npm run build:h5      # 产物 dist/build/h5
npm run sync:jar      # 复制进 ../src/main/resources/static/（旧页面挪成 legacy.html）
npm run build:mp      # 小程序产物 dist/build/mp-weixin，用微信开发者工具导入
npm run type-check
```

---

## 三、配置

配置文件 `src/main/resources/application.yml`，括号里是等价环境变量。改环境变量即可，不必重建镜像。

### 采集与存储

| 配置                                      | 默认               | 说明                           |
| --------------------------------------- | ---------------- | ---------------------------- |
| `app.source`                            | `cls-api`        | 取 `cls-api` / `mock`（假数据，断网看界面用）；写错启动即失败并列出可选值 |
| `app.interval-ms`（`INGEST_INTERVAL_MS`） | `90000`          | 服务端抓取间隔，不建议低于 30 秒           |
| `app.timezone`（`APP_TIMEZONE`）          | `Asia/Shanghai`  | 日切/配额/时间展示的唯一时区来源，别配 UTC 后再指望各接口自己换算 |
| `app.display.fulltext`                  | `true`           | `false` 时接口只返回 60 字摘要 + 原文链接 |
| `spring.datasource.url`（`DB_PATH`）      | `./data/news.db` | 容器里指向 `/app/data/news.db`    |
| `spring.task.scheduling.pool.size`      | `4`              | 采集 / 分析 / 指标摘要共用调度池            |
| `app.metrics.enabled`（`APP_METRICS_ENABLED`） | `true`     | 每 5 分钟往控制台打一行 `METRICS` 摘要，启动期定死 |
| `app.metrics.interval-ms`（`APP_METRICS_INTERVAL_MS`） | `300000` | 摘要间隔；低于 1 分钟只是把同一批数字重复更多遍 |

### 大模型（单条分析 + 自由问答共用一份 key）

| 配置                                         | 默认                         | 说明                                        |
| ------------------------------------------ | -------------------------- | ----------------------------------------- |
| `app.analysis.enabled`                     | `true`                     | 总开关，关闭后手动点击也拒绝，采集照常                       |
| `app.analysis.auto`                        | `false`                    | `true` = 抓进来就排队自动分析                       |
| `app.analysis.provider`                    | `deepseek`                 | `stub` = 空实现，不花钱                          |
| `app.analysis.daily-cap`                   | `300`                      | 全站每日分析次数，超限 429                           |
| `app.analysis.api-key`（`DEEPSEEK_API_KEY`） | 空                          | 全站唯一 key；留空则回落环境变量 → `~/.codex/auth.json` |
| `app.analysis.base-url`                    | `https://api.deepseek.com` | 换中转站改这里                                   |
| `app.analysis.model`                       | `deepseek-flash`           | 另有 `deepseek-v4-pro`                      |
| `app.analysis.max-tokens`                  | `2000`                     | 推理模型的思考过程也计入，别调小                          |
| `app.analysis.timeout-ms`                  | `30000`                    | 单次调用硬超时                                   |
| `app.http.timeout-ms`                      | `12000`                    | 抓财联社的超时                                   |

### 自由问答

| 配置                                                 | 默认         | 说明                         |
| -------------------------------------------------- | ---------- | -------------------------- |
| `app.agent.enabled`（`APP_AGENT`）                   | `true`     | 问答总开关                      |
| `app.agent.daily-cap`（`APP_AGENT_DAILY_CAP`）       | `100`      | 全站每日成功回答次数，失败不计数           |
| `app.agent.daily-attempt-cap`（`APP_AGENT_DAILY_ATTEMPT_CAP`） | `300` | 全站每日**发起**次数，含失败；`0` 不限 |
| `app.agent.max-concurrent`（`APP_AGENT_MAX_CONCURRENT`） | `4`   | 同时进行的问答数，拿不到许可立刻 429 BUSY；`0` 不限 |
| `app.agent.guest-daily-cap`（`APP_AGENT_GUEST_CAP`） | `5`        | 游客角色额度                     |
| `app.agent.provider`（`APP_AGENT_PROVIDER`）         | `deepseek` | 供应商能力组，换渠道只改这一组            |
| `app.agent.supports-tools`（`APP_AGENT_TOOLS`）      | `true`     | 不支持 tools 时问答直接 503        |
| `app.agent.supports-stream`（`APP_AGENT_STREAM`）    | `true`     | 不支持 SSE 时整包返回              |
| `app.agent.context-window`（`APP_AGENT_CTX`）        | `128000`   | 低于 16000 会被夹到 16000 并 WARN |
| `app.agent.max-tokens-out`                         | `8000`     | 单次输出上限                     |
| `app.agent.timeout-ms`                             | `60000`    | 单次调用超时，SSE 接口整体放宽到 4 倍     |
| `app.agent.probe-on-start`（`APP_AGENT_PROBE`）      | `false`    | 启动时真调一次核对 tools 可用性        |

`app.agent.model` / `base-url` / `api-key` 留空即继承 `app.analysis` 同名配置，不要单独配 key。

**key 取值顺序**：启动参数 `--app.analysis.api-key=sk-xxx` → 环境变量 `DEEPSEEK_API_KEY` → `~/.codex/auth.json` 的 `OPENAI_API_KEY`（仅在 `base-url` 指向 DeepSeek 时读）。

**新闻 RAG**（索引默认关、检索默认开，参数与阈值见 `docs/architecture.md`）。检索接口对全部角色开放，限次按账号、无账号按 IP；`/api/rag/index` 与 `/api/rag/state` 仍只给 `rw`：

| 配置 | 默认 | 说明 |
|---|---|---|
| `app.rag.index-enabled`（`APP_RAG_INDEX`） | `false` | 开了才向 embedding 渠道发请求 |
| `app.rag.search-enabled`（`APP_RAG_SEARCH`） | `true` | 关掉后 `/api/rag/*` 一律 503；前端搜索默认语义 |
| `app.rag.embedding.api-key`（`RAG_EMBEDDING_API_KEY`） | 空 | 单独一把 key，不复用 `DEEPSEEK_API_KEY` |
| `app.rag.embedding.base-url`（`RAG_EMBEDDING_BASE_URL`） | `https://api.siliconflow.cn` | 换供应商要同时换 `index-version` 并全量重算 |
| `app.rag.batch-size` | `16` | 免费档有固定 TPM，批太大只会 429 |
| `app.rag.default-days` | `180` | 检索缺省时间窗，索引仍是全量 |

**提示词**在 `src/main/resources/prompts/analyze-news.md`，改 `## System` / `## User` 两段后重启生效，无需重编译。  
占位符：`{{publishTime}}` `{{level}}` `{{stocks}}` `{{content}}`。

自由提问的 system prompt 在 `src/main/resources/prompts/agent-system.md`：`{{tools}}` 会按 `@Order` 顺序替换成工具名，
需要单独立规矩的工具（目前是 `find_related_news`）通过 `NewsTool.promptSection()` 自带段落，开关关掉时段落随之消失。

### 访问控制

| 配置                                                                | 默认                | 说明                             |
| ----------------------------------------------------------------- | ----------------- | ------------------------------ |
| `app.security.enabled`（`APP_AUTH`）                                | `true`            | 关闭后所有 `/api/**` 免凭证            |
| `app.security.username` / `password`（`APP_USER` / `APP_PASSWORD`） | `admin` / `admin` | 公网部署必须改密码；密码设成空串 + 开启鉴权 = 启动失败 |
| `app.security.read-only`（`APP_READONLY`）                          | 空                 | `user:pass,user2:pass2`，只读账号   |
| `app.security.guest`（`APP_GUEST`）                                 | `guest:guest`     | 游客账号，密码公开写在登录页；`0` 额度等于关闭      |
| `app.security.guest-daily-cap`（`APP_GUEST_DAILY_CAP`）             | `10`              | 游客每日分析次数，按角色汇总                 |
| `app.security.trust-forwarded-headers`（`APP_TRUST_XFF`）           | `false`           | 挂反向代理 / 隧道时开，否则访客全算一个 IP       |
| `app.security.token-access-ttl`（`APP_TOKEN_ACCESS_TTL`）           | `30m`             | access 令牌有效期                   |
| `app.security.token-refresh-ttl`（`APP_TOKEN_REFRESH_TTL`）         | `7d`              | refresh 有效期，一次性旋转              |
| `app.security.login-max-fails`（`APP_LOGIN_MAX_FAILS`）             | `5`               | 连续失败几次锁定                       |
| `app.security.login-lock`（`APP_LOGIN_LOCK`）                       | `15m`             | 锁定时长                           |
| `app.security.login-fail-delay`（`APP_LOGIN_FAIL_DELAY`）           | `200ms`           | 失败延迟，指数退避                      |
| `app.security.login-max-delay`（`APP_LOGIN_MAX_DELAY`）             | `2s`              | 延迟上限                           |

免鉴权路径：`/healthz`、`/`、`/index.html`、`/legacy.html`、`/assets/**`、`/static/**`、`/favicon.ico`、`/robots.txt`、`/apple-touch-icon*.png`。

### 启动示例

```bash
# 本机不开鉴权
APP_AUTH=false java -jar target/cls-news-0.2.0.jar

# 主账号 + 朋友只读 + 游客
APP_AUTH=true APP_USER=admin APP_PASSWORD='主密码' \
APP_READONLY='friend:密码' APP_GUEST='guest:guest' APP_GUEST_DAILY_CAP=10 \
java -jar target/cls-news-0.2.0.jar

# 验证登录流程（鉴权关闭时登录框不出现）
APP_AUTH=true APP_USER=admin APP_PASSWORD=t3st java -jar target/cls-news-0.2.0.jar
curl -s -X POST -u 1:1 localhost:8080/api/auth/token    # 期望 401
```

---

## 四、使用手册

### 登录

打开页面先出登录层（凭证由页面收集，不打浏览器原生框）。输入账号密码 → `POST /api/auth/token` 换一对令牌，  
之后所有请求带 `Authorization: Bearer`。access 过期会自动用 refresh 续期并重放，登录态与列表位置都保留。

登录页底部写着游客账号 `guest / guest`，可直接体验。改游客账号时同步改 `index.vue` 的 `.gate-guest` 文案。

默认主账号 `admin / admin`，用 `APP_PASSWORD` 覆盖。`APP_AUTH=false` 时不出登录层，顶栏挂「本地模式 · 无鉴权」。

| 账号        | 能力                               | 适用       |
| --------- | -------------------------------- | -------- |
| `rw`（主账号） | 全部功能：分析、问答、访客统计与明细               | 自己       |
| `guest`   | 列表 / 搜索 / 单条分析（10 次/日）/ 问答（5 次/日），无访客数据 | 演示给外人    |
| `ro`      | 只读：列表 / 搜索 / 聚合访客数，无分析、无问答、无明细   | 朋友 / 面试官 |

> 自由问答是 `POST`：`rw` 与 `guest` 可用，`ro` 会被 403（只读账号不产生花费）。付费探针 `POST /api/agent/provider/probe` 只给 `rw`。

### 页面操作

| 位置     | 操作                                                |
| ------ | ------------------------------------------------- |
| 顶栏第一行  | 品牌 + 抓取状态点（绿 = 正常）、账号标记、`退出`                      |
| 顶栏第二行  | `已收录 N 条`、`今日访客 / 累计`（仅 rw、ro）、`今日调用 N/配额`、上次抓取时间 |
| 顶栏按钮   | 放大镜 = 搜索浮层、太阳/月亮 = 主题（自动 / 浅 / 深）、`↻` = 立即刷新      |
| 列表     | 触底加载下一页；每 30 秒静默拉增量；切后台停轮询，回前台补一次                 |
| 单条     | 点「分析」出方向、置信度、关联个股、理由；失败显示重试入口                     |
| 搜索     | 输入即搜（320ms 防抖），`取消` 或桌面端 `Esc` 退出，退出后回到首屏         |
| 右下角小机器人 | 点它打开问答面板，输入问题回车发送；气泡提示会定时出现 |
| 问答面板   | 顶部「历史」看往次提问；回答里的 `[n]` 引用可点击，跳到列表对应条并高亮           |
| 问答中断   | 会话过期会弹页内浮层（列表不动），重新登录后自动续上                        |

### 换令牌与命令行访问

Basic 只能换票，不能直连业务接口（`curl -u` 打 `/api/**` 一律 401）：

```bash
H='http://localhost:8080'
TOK=$(curl -s -X POST -u admin:你的密码 "$H/api/auth/token" \
      | python3 -c 'import sys,json;print(json.load(sys.stdin)["accessToken"])')
curl -H "Authorization: Bearer $TOK" "$H/api/status"
```

### 访客明细（命令行）

```bash
curl -H "Authorization: Bearer $TOK" "$H/api/visits/logs"                  # 今天最新 50 条
curl -H "Authorization: Bearer $TOK" "$H/api/visits/logs?limit=200"        # 最多 500
curl -H "Authorization: Bearer $TOK" "$H/api/visits/logs?before=1234"      # 下一页，用上页的 nextBefore
curl -H "Authorization: Bearer $TOK" "$H/api/visits/logs?day=2026-11-12"   # 格式 yyyy-MM-dd
curl -H "Authorization: Bearer $TOK" "$H/api/visits/logs?ip=114.247."      # IP 前缀
curl -H "Authorization: Bearer $TOK" "$H/api/visits/logs?device=wechat"    # wechat|wecom|qq|mobile|tablet|desktop|bot|unknown
curl -H "Authorization: Bearer $TOK" "$H/api/visits/logs?format=csv" -o visits.csv
```

口径：同一 IP 60 秒内只落一行；人数看 `/api/visits` 的 `today` / `total`（按设备标识 + 自然日去重），  
不要拿明细的 `total` 当人数；`requesterIp` 是本次请求自己的 IP，用于确认 IP 记录是否生效。

### 手动触发分析

```bash
curl -H "Authorization: Bearer $TOK" -X POST "$H/api/news/1/analyze"
curl -H "Authorization: Bearer $TOK" -X POST "$H/api/analysis/retry-failed"
```

分析结果和新闻同一条记录（`analysis_status` / `analysis_json` / `analyzed_at` / `model`）。  
重启不会重算 `done` 的记录；`pending` 会补跑；进程中途被杀留下的 `analyzing` 会在启动时打回 `pending`。

---

## 五、接口

| 方法   | 路径                                     | 说明                                                         |
| ---- | -------------------------------------- | ---------------------------------------------------------- |
| GET  | `/healthz`                             | 唯一免鉴权；真读一次库，UP 200 / DOWN 503                              |
| GET  | `/api/news?limit=10`                   | 首屏，按发布时间倒序（`limit` 夹在 1~200）                               |
| GET  | `/api/news?since=<nextSince>&limit=50` | 增量，返回 id 更大的条目（**id 升序**）                                  |
| GET  | `/api/news?before=<id>&beforeTime=<t>&limit=10` | 向下翻历史：游标是 (发布时间, id) 一对，`beforeTime` 省略时退回只按 id（老客户端）   |
| GET  | `/api/news/search?q=关键词&limit=10`      | 标题 + 正文 LIKE 搜索；空格分词后多词 AND，翻页同样带 `before`+`beforeTime`  |
| GET  | `/api/news/{id}`                       | 单条                                                         |
| POST | `/api/news/{id}/analyze?force=false`   | 触发单条分析；`force=true` 仅 `rw`                                 |
| GET  | `/api/analysis/state?ids=1,2,3`        | 批量取分析状态                                                    |
| POST | `/api/analysis/retry-failed`           | `failed` 全打回 `pending`                                     |
| GET  | `/api/status`                          | 抓取状态、总数、分析进度与 token 用量、`role`                              |
| POST | `/api/agent/research`                  | 自由问答，整包返回                                                  |
| POST | `/api/agent/research/stream`           | 自由问答，SSE（`open`/`step`/`reasoning`/`delta`/`done`/`error`） |
| GET  | `/api/agent/threads`                   | 会话列表                                                       |
| GET  | `/api/agent/threads/{id}`              | 单会话回放（只返回本人会话，别人的 id 一律 404）                          |
| GET  | `/api/agent/provider`                  | 当前供应商能力                                                    |
| POST | `/api/agent/provider/probe`            | 真调一次核对 tools 可用性                                           |
| GET  | `/api/agent/usage`                     | 当日用量：尝试/成功/失败、tokens、耗时、额度余量、并发（仅 `rw`）          |
| POST | `/api/auth/token`                      | Basic 账号密码换令牌（全站唯一接受密码的端点）                                 |
| POST | `/api/auth/refresh`                    | refresh 换新令牌（旧的在 30 秒宽限内可用）                                |
| POST | `/api/auth/logout`                     | 按 session 作废                                               |
| POST | `/api/visit/ping`                      | 前端进页面调一次，记访客                                               |
| GET  | `/api/visits`                          | 访客聚合：今日 / 累计、设备与小时分布、近 N 天                                 |
| GET  | `/api/visits/logs`                     | 访客明细，支持 `day` `ip` `device` `format=csv`；游客与只读 403         |

`/api/news` 响应里带 `stats`，页面一个请求同时更新列表与状态栏。

游标契约：

```
GET /api/news?since=X&limit=N
→ items[]     id 升序
  nextSince   本次真正交付的最后一个 id；空页原样返回 X
  hasMore     游标之后是否还有积压
  maxId       全局最大 id，仅兼容老客户端，不要用它推进游标
```

---

## 六、运维

### 发版

从 `main` 的成功 CI 运行中复制 **Artifact ID**，在 **Actions → deploy → Run workflow** 选择 `main` 并输入该 ID。Runner 下载该 JAR 并通过 rsync 上传，服务器重建容器后检查 `/healthz`。回滚时输入旧版部署记录中的 ID。操作步骤见 [部署指南](DEPLOY.md#四发版与回滚)。

### 常用命令

```bash
# 健康
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/healthz

# 容器
docker compose ps
docker compose logs -f --tail=100 cls-news
docker compose up -d --build

# 备份 / 恢复（服务器上）
sudo systemctl list-timers cls-news-backup.timer      # 每天 03:30
sudo /opt/cls-news/deploy/cloud/backup.sh
sudo ./restore.sh <备份文件> --drill                   # 只读演练
sudo ./restore.sh <备份文件> --yes                     # 真恢复（先另存现库）
```


备份为 `sqlite3 .backup` + `PRAGMA integrity_check` + gzip，保留 7 天，当前 RPO 24 小时；
想改小时级只需把 timer 的 `OnCalendar=daily` 改成 `hourly`。

### 换密码 / 换 key / 换中转

1. 改 `.env`（`APP_PASSWORD` / `DEEPSEEK_API_KEY`）或仓库 Secrets；
2. `docker compose up -d` 重建容器；
3. 令牌存库，重启不掉登录态；改密码后旧令牌仍有效到过期，需要立即失效就重启并清 `auth_token` 表。

### 常见问题

| 现象 | 处理 |
|---|---|
| 8080 被占用 | `--server.port=18080`，或 `HOST_PORT=18080 docker compose up -d` |
| Maven 报 `Connect to 127.0.0.1:7897 failed` | 开 Clash，或 `mvn -s /tmp/mvn-settings-direct.xml ...`，或直接 `java -jar` |
| 改了代码线上没变 | 检查那次提交里有没有非 `.md` 文件；或在 Actions 里手动 Run workflow |
| healthz 90 秒不就绪 | `docker compose logs --tail=100`，多数是内存或端口 |
| 推送 GitHub 超时 | `git -c http.proxy=http://127.0.0.1:7897 -c http.version=HTTP/1.1 push` |
| 页面白屏 / 一直「正在连接」 | 看 `/healthz`，再看浏览器 Network 里 `/api/status` 的状态码 |
| 登录一直失败 | 核对 `.env` 的 `APP_USER` / `APP_PASSWORD`；连错 5 次会锁 15 分钟（429） |
| 分析返回 429 | 今日配额用尽（`daily-cap` / `guest-daily-cap`），或换票被限流 |
| 问答返回 503 `NOT_READY` | 没配模型 key，或 `supports-tools=false` |
| Navicat 连 `data/news.db` 报 14 / 5 | App Store 版有沙箱，读不到 WAL 的 `-wal`/`-shm`：先跑 `./tools/navicat-sync.sh`，再连 `~/Library/Containers/com.navicat.NavicatPremium/Data/Documents/cls-news-live.db`；要看实时数据用 IDEA 的 Database 面板 |

### 不要同时跑两个实例

两个进程会各自抓取、各自写日志到同一个 `run.log`；用 `lsof data/news.db` 确认有几个进程在连库。

---

## 七、测试

```bash
./mvnw test                            # 54 个测试类 / 353 个用例
./mvnw test -Dtest=NewsApiCursorTest   # 只跑游标那一组
```

不起 `@SpringBootTest`：`store` 与过滤器用真实 `JdbcTemplate` + `@TempDir` 临时 sqlite，
接口层用 standalone `MockMvc`，只把会联网的 `IngestJob` / `NewsSource` 换成假对象；建表直接执行生产用的 `schema.sql`。

| 测试类 | 覆盖 |
|---|---|
| `NewsStoreCursorTest` | `since` 过滤与排序都用 id；截断时游标落在已交付那条；`before` 复合游标翻页不重不漏，补采条目不跳过 |
| `NewsApiCursorTest` | 积压超过一页时 `nextSince` 停在交付处；空页游标不动 |
| `NewsStoreClaimTest` | 分析状态迁移；两线程抢同一条只有一个成功 |
| `LikePatternTest` | `%` `_` `\` 转义；空格分词的 AND 语义；搜索翻页不跳过补采条目 |
| `AnalysisQuotaTest` | 游客额度、全站上限、按 actor 计数、跨天清零、429 文案点明是哪个上限 |
| `AuthMatrixTest` | 三角色 × 各端点；401 不带 `WWW-Authenticate`；白名单不可绕过 |
| `AnalysisJsonTest` | 脏 JSON 只影响那一条 |
| `CitationCheckTest` | 合法引用按出现顺序去重；幻影被剥但正文标记保留；`[[#12]]` 归一化；`mentioned/stripped` 按「不同 id」数；超长编号不炸 |
| `ConversationTest` | 记忆拼进同一条 system、催答是 user、assistant 在 tool 之前且 id 对应、`all()` 是快照 |
| `ToolRoundTest` | 一轮多调用、单个失败不中断、引用 id 只收成功结果、hint 为空时回退「查「参数」」 |
| `MetricsDigestTest` | 堆按各代求和（只取一个池会少算一半）、`max=-1` 不计入、gc/http 打增量且累计不被清零、缺指标不抛异常、配置键与默认值钉住 |
| `RoundsTest` | 问答轮控的判定表（21 格参数化 + 2 条边界断言）+ 9 条 T/A/E 轨迹：最多 5 次 chat、收束轮不认工具请求、空手计数不被工具轮清零 |

---

## 八、目录

```
src/main/java/com/herc/clsnews/
├── config/                      AppProps（全部可调参数）/ BeanChoice（按 id 装配）
├── source/                      来源适配：NewsSource / ClsApiSource / MockSource / Sources（装配点）
├── model/                       News / RawItem（存储行）
├── read/                        NewsView / NewsViewFactory（对外唯一形状）
├── classify/                    纯规则判定：NewsBoard（栏目）/ TitleRules / StockCodes
├── store/                       NewsStore / VisitStore / AccessLogStore
├── job/                         IngestJob / AnalysisWorker / AnalysisHousekeeping / AccessLogCleaner / MetricsDigest
├── ai/                          分析编排 / 额度 / 执行器、Analyzer 实现与装配点、提示词、key 解析
├── agent/                       自由问答：主循环、轮控（Rounds）、对话簿（Conversation）、工具轮（ToolRound）、引用校验（CitationCheck）、Spring AI 适配器与渠道探针、会话记忆、落库
└── web/                         按资源拆的控制器、状态拼装、日志导出、Bearer 鉴权、令牌、限流

src/main/resources/
├── static/                      前端产物（index.html + assets/，旧页面留作 legacy.html）
├── prompts/analyze-news.md      分析提示词与输出结构
├── prompts/agent-system.md      自由提问的 system 提示词（{{tools}} 由注册表填充）
└── schema.sql                   建表

src/test/java/com/herc/clsnews/   54 个测试类

docs/                            架构、业务流程与阈值（单份 architecture.md）
web/                             前端源码（uni-app，构建说明见 web/README.md）
deploy/cloud/                    部署、备份、恢复脚本与 systemd timer
deploy/laptop/                   本机 launchd 常驻（备用）
tools/eval/                      分析质量评估：labels.csv + score.py
```

---

## 九、文档

仓库只保留三份文档，各自管一件事。规则、阈值、协议改动请同步改对应文档（代码里不写块注释，`//` 只写一行约束）。

| 文档 | 管什么 |
|---|---|
| [README.md](README.md) | 技术栈、功能、快速开始、配置、使用手册、接口、运维速查 |
| [docs/architecture.md](docs/architecture.md) | 架构与业务流程、三条 AI 链路、横切约定、判据与阈值、存储、权限额度 |
| [DEPLOY.md](DEPLOY.md) | 上线、换机器、日常运维、备份恢复、故障排查 |

决策过程与踩坑记录只在本地 `notes/`（已 gitignore），不进仓库。`docs/architecture.md` 里保留了每条规则的**理由和代价**，但去掉了当时的实测数据与阶段方案——那些属于过程，查 git log 或找作者。
