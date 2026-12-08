# 部署上线

这份文档分三块：**线上现在到底是什么样**、**换机器怎么从零重建**、**日常运维/备份/排障**。

> 分工：[deploy/cloud/README.md](deploy/cloud/README.md) 是逐步命令版（含备份恢复的全部细节），
> 本文件偏「为什么这么定、边界在哪、出事看哪里」。两份有重叠，但不要一份写完另一份就不管 ——
> 重叠部分以本文件为准（它是按线上实测状态写的）。

---

## 零、线上现状（一页速览）

以下数字是 2026-11-13 在服务器上实测的，不是估计；备案/HTTPS 相关按 2026-12-04 更新：

| 项 | 现状 |
|---|---|
| 机器 | 阿里云 ECS，杭州，2 vCPU / 1740 MB / 40G 系统盘（已用 16%），Ubuntu 24.04.5 LTS |
| 入口 | `https://news.herongcan.icu`（A 记录直连 ECS，Nginx 反代 + Let's Encrypt）。8080 已收回回环地址，公网只剩 443 |
| 容器 | `cls-news:0.2.0`（运行镜像 568MB，基础 JRE 432MB），`mem_limit 512m`，`restart: unless-stopped` |
| 实测占用 | 常驻 198 MiB / 512 MiB，CPU 0.09%，`load average 0.04` |
| 数据 | 命名卷 `cls-news_cls-data` → `/app/data/news.db`（WAL 模式） |
| 备份 | `/opt/cls-news-backup`，systemd timer 每天 03:30（`Persistent=true`），保留 7 天，一份约 230KB |
| 明细清理 | 应用内 `AccessLogCleaner` 每天 04:40 删 90 天前的 `access_log` |
| 发版 | `main` CI 保存 JAR → 手动指定 Artifact ID → rsync → 远端构建并启动容器 |
| 账号 | 单账号 Basic，十来个人共用（**弱项**：密码一改全组要重新发，见 `.env` 的 `APP_READONLY` / `APP_GUEST`） |
| 域名 | `news.herongcan.icu` A → `8.136.19.57`，Cloudflare 侧「仅 DNS」（灰云）。**ICP 备案 2026-12-04 通过：粤ICP备2026197923号**，接入商阿里云 |
| 证书 | Let's Encrypt，certbot 签发（webroot），`certbot.timer` 自动续期，续期后靠 `renewal-hooks/deploy/reload-nginx.sh` 让 Nginx 重读。SAN 含 `news` / `herongcan.icu` / `www` 三个名字 |
| 主域名 | `herongcan.icu`、`www.herongcan.icu` A → 同一台，Nginx **301 → `https://resume.herongcan.icu`**（`deploy/cloud/nginx/apex-redirect.conf`） |
| 简历站 | 独立机器 `47.112.215.31`（Alibaba Cloud Linux 3，dnf 装 certbot）：nginx 单文件 `/etc/nginx/conf.d/resume-site.conf`，80 + 443 同块监听，证书 `resume.herongcan.icu` 独立签发，`certbot-renew.timer` 续期 |

服务端依赖：Docker 29.1.3（compose 2.40.3）、宿主机 `sqlite3` 3.45.1（备份脚本用）、
Nginx 1.24 + certbot（HTTPS 入口）、开放端口 **22 / 80 / 443**。
没有外部数据库、没有 Redis。`cloudflared` 还装着，但已不承载对外流量 —— 留作回滚通道，理由见下。

### 0.1 为什么从 Tunnel 换成直连（2026-12-04）

备案之前靠 Cloudflare Tunnel 活着：出站长连接，公网零入站端口，绕开运营商按 Host 头做的拦截。
备案通过后这条路必须让位，原因不是技术，是**备案的绑定关系**：

- 备案把「域名」绑在「接入商」（阿里云）上。阿里云会做接入核查：访问域名、核对解析是否指向自己的 IP、
  页面内容是否与备案信息一致。隧道记录解析到 `<id>.cfargotunnel.com`、流量从境外边缘回源，
  核查看到的是「域名没指向阿里云 + 链路在境外」，属于**接入信息不实**。
- 后果不是警告：轻则要求限期整改，重则注销备案。注销后重走一遍要 20 天，期间域名直接不可用。
- 顺带解决了老问题：微信小程序要求服务器域名是**已备案的 HTTPS 域名**，现在才具备条件。

现状与旧方案的差别只有一处：**80/443 从「不开」变成「必须开」**，安全性靠 Nginx + 强密码 + HSTS 兜，
不再是「零入站端口」。这是备案的代价，认了。

`cloudflared` 不卸：Nginx 或证书彻底搞不定时，把 DNS 换回隧道记录几分钟能恢复访问。
只要 DNS 里没有隧道记录指向它，进程留着不影响备案合规。

### 0.2 主域名跳转（herongcan.icu → 简历站）

`herongcan.icu` 和 `www` 的 A 记录都指向这台，靠 Nginx 做 301，配置在
[deploy/cloud/nginx/apex-redirect.conf](deploy/cloud/nginx/apex-redirect.conf)：

```
http(s)://herongcan.icu/任意路径 → 301 → https://resume.herongcan.icu/任意路径
```

三个决定的理由：

- **为什么不用 Cloudflare Redirect Rule**：能实现同样的跳转，但流量要先到境外边缘，
  和当初隧道的问题一模一样（接入信息不实）。跳转必须发生在阿里云的机器上。
- **为什么 apex 不能用 CNAME**：DNS 标准不允许 apex 挂 CNAME，只能 A/ALIAS。
- **为什么 301 不是 302**：永久入口，权重并给简历站，而不是每次现问一遍。

证书与 `news` 共用一张（SAN 里三个名字），签的时候用 `--expand --cert-name news.herongcan.icu`，
少维护一份续期。简历站那台是独立证书、独立续期，两边互不影响。

**备案之后的合规待办：**

| 项 | 状态 | 说明 |
|---|---|---|
| 首页页脚展示备案号 | 已做（`web/src/pages/index/index.vue` 的 `.beian`） | 显示 **`粤ICP备2026197923号-1`** 并链接 `beian.miit.gov.cn`，只在 H5 渲染 |
| 全站禁止搜索引擎收录 | 已做（`static/robots.txt`） | 个人主体不得从事新闻信息服务；库里是财联社全文，被索引成「新闻站」等于把超范围写在明面上 |
| 公安联网备案 | **进行中** | 阿里云备案订单已出「数据码」（短信发到主体负责人），拿它去 `beian.mps.gov.cn` 关联，主体和网站信息免填；通过后在页脚加公安备案号 + 图标 |
| 微信小程序服务器域名 | **待办** | 后台填 `news.herongcan.icu`；业务域名还需把校验文件放到站点根目录 |

> 备案号有两种粒度：**主体备案号** `粤ICP备2026197923号`、**网站备案号** `粤ICP备2026197923号-1`。
> 同一主体开第二个站会是 `-2`，所以页脚用的是带序号的那个 —— 阿里云备案详情里
> 「关联网站备案号」写的就是它，照抄不会错。


---

## 一、机器怎么选（当前这台就是按这个标准买的）

| 维度 | 结论 | 理由 |
|---|---|---|
| 地域 | 国内（杭州） | 财联社 API 在境内，海外机房实测会被风控，表现为「时好时坏 + 日志全是超时」 |
| 规格 | 2 核 2G 足够，1 核 1G 也能跑 | 容器限 512m，实测常驻 198MiB；**但 1G 机器必须加 swap**，否则 OOM killer 只留一句 `Killed` |
| 磁盘 | 40G 系统盘 | 库现在 600KB 级，日志有 `max-size: 10m / max-file: 3` 兜着，磁盘不是瓶颈 |
| 计费 | 包年包月 | 不只是便宜：按量付费/试用实例会被回收，跑长期服务不能这么用；当初还靠它生成备案服务码（2026-12-04 已备案通过，这一条不再是约束） |
| 系统 | Ubuntu 24.04 LTS | 命令都按这个写；22.04 也行 |

**不要买香港/新加坡节点**：便宜一点，但财联社对海外 IP 有风控。

### 为什么不直接用云数据库/托管服务

- **不上 RDS**：现在库是 600KB、日增 400 行、单实例读写，换 RDS 只增加网络往返和月度账单。
  但要注意：**上 RDS 之前必须先补测试**，因为现有 SQL 里用了 `UPDATE ... RETURNING`
  （MySQL 不支持）、`INSERT ... ON CONFLICT`（PG 语法不同），不是改连接串就能切的。
- **不上 K8s**：SQLite 的 POSIX 文件锁只在单机有效，NFS/多节点共享被 SQLite 官方明确禁止（会损坏库）。
  要做高可用必须先把存储换掉，那是另一个项目。

---

## 二、从零重建（换机器时照这一节做）

前提：你手上有仓库写权限、能拿到 DeepSeek key、能改 DNS。

### 1. 系统准备

```bash
# 装 Docker（国内用阿里云镜像源，官方源在大陆机器上会卡在 TLS 握手）
curl -fsSL https://get.docker.com | bash -s docker --mirror Aliyun
systemctl enable --now docker

# 备份脚本要用宿主机的 sqlite3：运行镜像是 JRE，里面没有这个命令
apt-get update && apt-get install -y sqlite3

docker --version && docker compose version && sqlite3 --version
```

2G 及以下内存的机器加 swap 当保险（不是可选项）：

```bash
fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
echo '/swapfile none swap sw 0 0' >> /etc/fstab
```

安全组入方向只开三个端口：**22**（GitHub runner 要能 ssh 进来）、**80**（ACME 挑战 + 跳 HTTPS）、
**443**（对外唯一入口）。

**8080 不要开。** 容器已经绑在 `127.0.0.1`，开了也不起作用；真正的风险是有人把 `BIND_ADDR`
改回 `0.0.0.0` 图省事 —— 那时敞着的 8080 既绕过 TLS（Basic 密码明文），又能伪造
`X-Forwarded-For` 污染访客统计。层层关掉比事后排查便宜。

### 2. 放代码

```bash
ssh root@服务器IP 'mkdir -p /opt/cls-news'
rsync -az --exclude '.git' --exclude '.idea' --exclude '.env' \
  --exclude 'data' --exclude 'logs' --exclude '*.log' \
  ./ root@服务器IP:/opt/cls-news/
```

`.env` 必须排除在 rsync 之外 —— 里面是密码和 key，`--delete` 会把它删掉。

### 3. 写 `.env`（线上就是这些行）

```ini
TZ=Asia/Shanghai
DB_PATH=/app/data/news.db
APP_AUTH=true
APP_USER=admin
APP_PASSWORD=换成你自己的密码
APP_READONLY=朋友:密码
APP_GUEST=guest:guest
APP_GUEST_DAILY_CAP=10
BIND_ADDR=127.0.0.1
APP_TRUST_XFF=true
HOST_PORT=8080
MEM_LIMIT=512m
DOCKERFILE=deploy/cloud/Dockerfile.runtime
DEEPSEEK_API_KEY=sk-xxxx
```

`chmod 600 .env`。几个最容易错的：

- **`DOCKERFILE` 不写**就回落到根目录的多阶段 Dockerfile，远端要现拉 500MB 的 maven 镜像，
  4M 带宽十几分钟，还容易被 OOM —— 而 `cls-news:0.2.0` 只需要一个 36MB 的 jar + JRE。
- **`MEM_LIMIT`** 按 `free -m` 的总内存定：≤1000MB 用 `384m`（1G 机器）、≤1600MB 用 `448m`、否则 `512m`。
  写大了会被 OOM killer 反复杀，症状是「容器过一会儿就重启」。
- **`BIND_ADDR=127.0.0.1` 与 `APP_TRUST_XFF=true` 是一对，必须同时成立。**
  绑回环 + 信 XFF：真实 IP 只能由 Nginx 注入，客户端伪造不了，统计才是真的。
  只开 XFF 不绑回环 → 谁知道 8080 谁就能刷假 IP；只绑回环不开 XFF → 访客全记成 `127.0.0.1`。
- **`APP_GUEST`** 是给外人试的账号：能点分析，但每天只有 `APP_GUEST_DAILY_CAP` 次，
  且访客数据整个不可见。它的密码**公开写在登录页上**（`index.html` 的 `.gate-guest` 那行），
  所以改账号时两处要一起改，否则来试的人会一直 401。
  这个账号的止损线就是那个额度，设 `APP_GUEST_DAILY_CAP=0` 等于关闭游客权限。
- **`APP_READONLY` / `APP_GUEST` / `APP_GUEST_DAILY_CAP` 三行会被 `deploy.sh` 回读沿用**，
  在服务器上手动加了就不会被下次发版冲掉 —— 但别指望「只改远端不写进来」能永久生效，
  重建机器时这份就是唯一来源。

> 不要留空 `APP_PASSWORD`。开了鉴权但密码为空时进程会**直接退出**，这是故意的：
> 「以为开了鉴权」比「明说没开」危险得多。

### 4. 构建并启动

```bash
ssh root@服务器IP 'cd /opt/cls-news && docker compose up -d --build'
ssh root@服务器IP 'cd /opt/cls-news && docker compose ps'      # 等 STATUS 变 healthy，约 20-40 秒
```

首次启动会立刻抓一轮，几秒后库里就有 50 条。

### 5. 接 HTTPS（Nginx + Let's Encrypt）

```bash
# 前提：news 的 A 记录已指向本机，Cloudflare 侧是「仅 DNS」，安全组开了 80/443
sudo DOMAIN=news.herongcan.icu EMAIL=你的邮箱 ./deploy/cloud/setup-https.sh
```

脚本幂等，做四件事：装 nginx/certbot → 用最小配置撑起 80 让 ACME 通 → 签发证书 →
装正式配置（[deploy/cloud/nginx/cls-news.conf](deploy/cloud/nginx/cls-news.conf)）并 reload。
证书已存在就跳过签发，只重装配置。

几个必须知道的点：

- **CF 代理必须是灰云。** 橙云时 http-01 挑战会被 CF 边缘接走，certbot 必然失败，
  而且报错是 "Invalid response from ... 403"，很容易误判成安全组没开。
- **首次签发时全量配置跑不起来**：`ssl_certificate` 指向的文件还不存在，`nginx -t` 直接报错。
  脚本会先挂一个只跑 80 的临时站点，签完再换成正式配置 —— 中途 `sites-enabled` 里
  短暂出现 `cls-news-bootstrap.conf` 是正常的，不是残留。
- **续期不靠人**：`certbot.timer` 每天两次检查，剩余 30 天内自动续。
  但 Nginx 把证书读在内存里，续完不会自己生效，脚本装了
  `/etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh` 补这一刀。
- **SSE 必须单独验**：页面里问一句，看答案是不是逐字出来。若「卡十几秒然后整段冒出」，
  就是 `proxy_buffering off` 那段被删了 —— 这是这套配置里唯一容易在改配置时丢的东西。

验证：

```bash
curl -sI http://news.herongcan.icu | head -3                                    # 301 → https
curl -s https://news.herongcan.icu/healthz                                     # {"status":"UP",...}
curl -so /dev/null -w '%{http_code}\n' https://news.herongcan.icu/api/status   # 401
openssl x509 -in /etc/letsencrypt/live/news.herongcan.icu/fullchain.pem -noout -dates
```

### 6. 验收（四条，缺一不可）

```bash
curl -s localhost:8080/healthz                      # ① 必须 {"status":"UP",...}
curl -s -o /dev/null -w '%{http_code}\n' localhost:8080/api/status   # ② 必须 401
curl -s -o /dev/null -w '%{http_code}\n' -u admin:密码 localhost:8080/api/status  # ③ 必须 200
curl -s -u admin:密码 localhost:8080/api/status | grep -o '"analysisReady":[a-z]*'  # ④ 看 key 生效没
```

第 ② 条最容易被跳过也最要命：**返回 200 说明 `.env` 没被读到**，全文库正在公网上裸奔。
排查用 `docker compose config | grep APP_AUTH`。

`analysisReady=false` 说明 key 没配好。这时采集和页面都正常，只是点「分析」会拿 503 ——
补上 key 后 `docker compose up -d` 即可，不需要 `retry-failed`。

### 7. 装备份

```bash
# 手动跑一次，确认能通
/opt/cls-news/deploy/cloud/backup.sh

# 装成 systemd timer（每天 03:30，Persistent=true 补跑）
cp /opt/cls-news/deploy/cloud/cls-news-backup.{service,timer} /etc/systemd/system/
systemctl daemon-reload && systemctl enable --now cls-news-backup.timer
systemctl list-timers cls-news-backup.timer
```

细节（含恢复演练）见 [deploy/cloud/README.md](deploy/cloud/README.md)。

### 8. 配置手动发版

仓库 Settings → Secrets and variables → Actions：

| 名称 | 值 |
|---|---|
| `SSH_HOST` | 纯 IP，**不带 `root@`**（`ssh-keyscan` 不认） |
| `SSH_KEY` | 部署私钥全文，含 `-----BEGIN/END-----` 两行，**不要 passphrase**（CI 里没有终端） |
| `DEEPSEEK_API_KEY` | 可选，未设置时沿用远端 `.env` 里已有的值 |
| `RAG_EMBEDDING_API_KEY` | 远端 `.env` 已配置时可省略 |

私钥用 `ssh-keygen -t ed25519 -N '' -f ~/.ssh/cls-news-deploy` 生成，公钥 `ssh-copy-id` 到服务器。
`main` 上的 CI 通过后，按第四节选择产物并手动发版。

---

## 三、日常运维

```bash
cd /opt/cls-news

docker compose logs -f --tail=100      # 实时日志（分析失败、采集超时都在这）
docker compose restart                 # 改了 .env 之后
docker compose ps                      # 看 healthy 和重启次数
docker stats --no-stream cls-news      # 内存/CPU 实际占用
```

### 改东西的正确姿势

| 改什么 | 怎么做 | 要不要重建镜像 |
|---|---|---|
| 密码、API key、抓取间隔 | 改 `.env` → `docker compose up -d` | 不要 |
| Java 代码 / 提示词 | PR 合并到 `main` → CI 成功 → 在 Actions 输入 Artifact ID 发版 | 要（打在 JAR 里） |
| 应急：直接改线上代码 | `./deploy/cloud/deploy.sh root@IP` 手动推一次 | 要 |

> 提示词改一次就要重建镜像，是这个设计的已知代价。好处是配置和代码一起版本化，
> 不会出现「线上提示词和仓库里不一致」。真变频繁了就把 `prompts/` 挂成卷。

**改密码没有热更新**：`BasicAuthFilter` 继承 `OncePerRequestFilter`，它的 `doFilter` 是 `final`，
CGLIB 生成不了刷新代理，所以接 Nacos 之类的配置中心也刷新不到它。换密码 = 改 `.env` + 重启容器。

### 四种「定时任务」别混

| 时间 | 谁跑的 | 干什么 |
|---|---|---|
| 每 90 秒 | 应用内 `IngestJob` | 抓一轮财联社（`app.interval-ms`） |
| 每天 03:30 | systemd `cls-news-backup.timer` | `sqlite3 .backup` → 校验 → gzip → 清理 7 天前 |
| 每天 04:40 | 应用内 `AccessLogCleaner` | 删 90 天前的访问明细（错开备份） |
| 每天两次 | systemd `certbot.timer` | 剩余 30 天内自动续证书，续完 reload nginx |

证书续期不用管，但要会查：`certbot certificates` 看到期日，`systemctl list-timers certbot.timer` 看下轮检查。
续期失败最常见的两个原因：安全组把 80 关了（webroot 挑战进不来）、
或者 DNS 又被改回橙云/隧道（挑战被 CF 接走）。

### 查数据

运行镜像是 JRE，**里面没有 sqlite3**，别用 `docker compose exec` 去查。两条路：

```bash
# ① 接口（首选，页面和脚本都用它）
curl -s -u admin:密码 'localhost:8080/api/status' | python3 -m json.tool
curl -s -u admin:密码 'localhost:8080/api/visits/logs?limit=50'
curl -s -u admin:密码 'localhost:8080/api/visits/logs?day=2026-11-12&device=wechat'
curl -s -u admin:密码 'localhost:8080/api/visits/logs?format=csv' -o visits.csv

# ② 宿主机上只读查库（一定要 -readonly，别抢写锁）
DB=/var/lib/docker/volumes/cls-news_cls-data/_data/news.db
sqlite3 -readonly "$DB" "select analysis_status, count(*) from news group by 1"
sqlite3 -readonly "$DB" "select day, count(distinct ip) uv, sum(hits) pv from visit group by day order by day desc"
```

> 8080 只绑 `127.0.0.1`，所以**本机 curl `localhost:8080` 时 `remoteAddr` 是 `127.0.0.1`**
> （docker-proxy 转发，不是真实客户端）。`/api/visits/logs` 里 `requesterIp=127.0.0.1`
> 只在自己机器自测时出现，不是 bug。真实 IP 由 Nginx 通过 `X-Real-IP` 注入，
> 前提是 `.env` 里 `APP_TRUST_XFF=true`。要按公网口径验证统计，就打通域名那条路。

---

## 四、发版与回滚

### 发版

1. 在 GitHub 打开 **Actions → ci**，找到目标提交在 `main` 上的成功运行。在 **Summary** 里复制 **Artifact ID**。
2. 打开 **Actions → deploy → Run workflow**，选择 `main`，把数字填入 `artifact_id`。`reason` 可填写发版原因。
3. 等待任务成功。部署会取出该 ID 对应的 JAR，检出对应提交的部署脚本和 Docker 配置，通过 rsync 上传，随后在服务器重建镜像并检查 `/healthz`。成功后，部署的 **Summary** 会记录 Artifact ID 和提交 SHA。

合并到 `main` 会触发 CI。部署只接受本仓库 `main` 更新触发且整条 CI 成功的运行产物，所以前端构建失败也会挡住部署。容器重启期间服务会短暂中断。

### 回滚

在 **Actions → deploy → Run workflow** 选择 `main`，把 `artifact_id` 换成上一次成功部署的 ID。可以从那次部署的 **Summary** 找到它。

JAR 的配置保留期为 30 天。功能上线后，首条成功的 `main` CI 才会发布第一个可选版本。产物过期后，可以把要恢复的改动提交到 `main`，通过 CI 生成新产物再发版。

回滚会用旧版 JAR 和对应提交的部署文件重建容器，继续使用线上 SQLite 数据卷。如果新版改过表结构或数据格式，先确认旧版能读取和使用当前数据。

---
