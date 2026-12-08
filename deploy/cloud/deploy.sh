#!/usr/bin/env bash
#
# 一键部署到云服务器。
#
# 用法（首次）：
#   DEEPSEEK_API_KEY=sk-xxxx ./deploy/cloud/deploy.sh root@1.2.3.4
#
# 用法（之后只更新代码，key 沿用远端已有的）：
#   ./deploy/cloud/deploy.sh root@1.2.3.4
#
# 可覆盖的变量：
#   REMOTE_DIR  远端目录，默认 /opt/cls-news
#   HOST_PORT   宿主机端口，默认 8080（只绑回环，由 Nginx 反代，不再对外）
#   BIND_ADDR   容器端口绑定地址，默认 127.0.0.1。
#               应急时才改成 0.0.0.0（Nginx 挂了要临时用 IP:8080 救场），
#               改完记得连同安全组一起恢复，否则等于留了个绕过 TLS 的后门。
#   APP_PASSWORD 访问密码，默认 admin
#   APP_USER     访问账号，默认 admin
#   APP_READONLY 只读账号 user:pass,user:pass2（不给就沿用远端，不会被清空）
#   APP_GUEST     游客账号 user:pass（能分析但每天有额度上限，看不到访客数据；
#                不给就沿用远端，不会被清空）
#   APP_GUEST_DAILY_CAP 游客账号每天能分析几条，默认 10；同样沿用远端
#   DOMAIN      对外域名，默认 news.herongcan.icu
#   DOMAIN_READY 1 = 域名已备案可对外（默认），0 = 只在 IP 上验证
#
set -euo pipefail

HOST="${1:-}"
if [[ -z "$HOST" ]]; then
  cat >&2 <<'USAGE'
用法：DEEPSEEK_API_KEY=sk-xxxx ./deploy/cloud/deploy.sh root@<公网IP>

第一次必须带 DEEPSEEK_API_KEY（服务器上没有 ~/.codex/auth.json 可回落，
不带的话分析功能会静默降级成「只采集不分析」）。
USAGE
  exit 1
fi

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
REMOTE_DIR="${REMOTE_DIR:-/opt/cls-news}"
HOST_PORT="${HOST_PORT:-8080}"
DOMAIN="${DOMAIN:-news.herongcan.icu}"
# 域名是否已备案可对外。2026-12-04 起默认 1。
#
# 历史：备案前默认 0，因为运营商按 Host 头拦截未备案域名，把域名发给同事只会看到
# 拦截页，会以为服务挂了。现在备案号是粤ICP备2026197923号，解析直连本机，
# 这个开关只在「证书没配好、想先只用 IP 验证」时手动设 0。
DOMAIN_READY="${DOMAIN_READY:-1}"
if [[ "$HOST_PORT" == "80" ]]; then PORT_SUFFIX=""; else PORT_SUFFIX=":$HOST_PORT"; fi
cd "$PROJECT_DIR"

say() { printf '\033[36m[deploy]\033[0m %s\n' "$*"; }
die() { printf '\033[31m[fatal]\033[0m %s\n' "$*" >&2; exit 1; }

# ---------- 0. 本地构建 jar ----------
# jar 在本地打，不交给 2核2G 的服务器去跑 Maven：
# 那边内存不够会被 OOM killer 直接杀掉，日志里只有一句 Killed，很难查。
JAR="target/cls-news-0.2.0.jar"
if [[ -n "${CI:-}" ]]; then
  # GitHub Actions 里 jar 由流水线的「打包」步骤产出，这里不重复构建。
  # 顺带不设 JAVA_HOME —— 下面的默认值 /opt/homebrew/opt/openjdk 是 macOS 路径，
  # 在 ubuntu runner 上不存在。
  say "CI 环境：跳过本地构建（jar 来自流水线上一步）"
else
  export JAVA_HOME="${CLS_JAVA_HOME:-/opt/homebrew/opt/openjdk}"
  if [[ ! -f "$JAR" ]] || [[ -n "$(find src pom.xml -newer "$JAR" -type f -print -quit 2>/dev/null)" ]]; then
    say "本地打包（源码比 jar 新，或 jar 不存在）"
    # 用 mvnw 而不是系统 mvn：Maven 版本锁在仓库里，不依赖本机装的是哪个版本。
    # 之前就因为本机 3.5.9 编译 maven-compiler-plugin 3.14.0 直接失败。
    [[ -x ./mvnw ]] || chmod +x ./mvnw
    ./mvnw -q -B -DskipTests package || die "本地构建失败，先把编译错误修掉"
  else
    say "jar 是最新的，跳过构建"
  fi
fi
[[ -f "$JAR" ]] || die "构建后仍找不到 $JAR"

# ---------- 1. 连通性 ----------
say "检查 SSH 连通性 $HOST"
if ! ssh -o ConnectTimeout=8 -o BatchMode=yes "$HOST" 'echo ok' >/dev/null 2>&1; then
  if [[ -n "${CI:-}" ]]; then
    die "连不上 ${HOST}：检查仓库 Secrets 里的 SSH_HOST / SSH_KEY，以及安全组是否放行 22 端口（来源 0.0.0.0/0）。"
  fi
  die "连不上 ${HOST}：确认 IP、SSH 密钥已配置（ssh-copy-id）、安全组放行了 22 端口。"
fi

# ---------- 2. 远端 Docker ----------
if ! ssh "$HOST" 'command -v docker' >/dev/null 2>&1; then
  die "远端没装 Docker。先执行 deploy/cloud/README.md 里的「装 Docker」一节。"
fi

say "检查远端 Docker 是否在跑"
ssh "$HOST" 'docker info' >/dev/null 2>&1 || die "Docker 装了但没运行：ssh $HOST 'systemctl enable --now docker'"

# ---------- 3. 复用远端已有的 key ----------
REMOTE_ENV="$REMOTE_DIR/.env"

# 这里必须把远端 key 先读进本地变量，不能在「写 .env 的管道内部」才去取。
# 踩过的坑：写 .env 用 `cat > $REMOTE_ENV`，这个重定向在 SSH 连接一建立就把远端文件
# 截断了；如果取 key 的 `ssh grep $REMOTE_ENV` 放在同一个管道的 else 分支里，
# 读到的一定是刚被清空的文件，于是 key 静默丢失、analysisReady 变 false，
# 而脚本第 3 步的「远端已有 key」检查是在截断之前跑的、照样通过 —— 极难察觉。
API_KEY="${DEEPSEEK_API_KEY:-}"
if [[ -z "$API_KEY" ]]; then
  API_KEY="$(ssh "$HOST" "sed -n 's/^DEEPSEEK_API_KEY=//p' $REMOTE_ENV 2>/dev/null | head -1" 2>/dev/null || true)"
  if [[ -z "$API_KEY" ]]; then
    die "没有 DEEPSEEK_API_KEY，远端也没有。带上再跑：DEEPSEEK_API_KEY=sk-xxxx $0 $HOST"
  fi
  say "沿用远端已有的 DEEPSEEK_API_KEY（${#API_KEY} 字符）"
fi

# 访问密码固定 admin/admin（可用 APP_PASSWORD 覆盖）。
# 这里从「随机生成 + 沿用远端旧密码」改成固定值，是因为多人共用一个账号：
# 每次部署重新生成，十个同事的浏览器会集体 401，而他们只会觉得「你这工具又坏了」；
# 沿用旧密码又会让密码散落在每个人的历史记录里、自己都说不清是哪个。
# 固定一个大家事先说好的，反而最省事。
APP_PW="${APP_PASSWORD:-admin}"
APP_USER_NAME="${APP_USER:-admin}"
say "访问账号 ${APP_USER_NAME} / ${APP_PW}"

# ---------- 4. 推代码 ----------
say "同步代码到 $HOST:$REMOTE_DIR"
ssh "$HOST" "mkdir -p $REMOTE_DIR"
# 排除项说明：
#   data/ logs/ 是本机产物，传上去只会污染云端、甚至用旧库覆盖新库
#   target/ 只放行那一个 jar（服务器上要用它打运行镜像），其余 class 文件不传
#   .env 单独写（里面有密码），不进 rsync，避免被 --delete 误删
rsync -az --delete \
  --exclude '.git' \
  --exclude '.idea' \
  --exclude '*.iml' \
  --include 'target/' \
  --include 'target/cls-news-0.2.0.jar' \
  --exclude 'target/*' \
  --exclude 'data' \
  --exclude 'logs' \
  --exclude '.env' \
  --exclude 'deploy/laptop/config.env' \
  --exclude '*.log' \
  --exclude '.DS_Store' \
  --exclude 'web/node_modules' \
  --exclude 'web/dist' \
  "$PROJECT_DIR/" "$HOST:$REMOTE_DIR/"

# ---------- 5. 写 .env ----------
# 按远端实际内存自动定容器上限。1G 的小机器（阿里云试用、轻量最低配）
# 如果按 512m 跑，加上系统本身和 Docker，很容易被 OOM killer 干掉，
# 表现是容器反复重启、日志只有一句 Killed，极难往内存上想。
REMOTE_MEM_MB="$(ssh "$HOST" "free -m 2>/dev/null | awk '/^Mem:/{print \$2}'" 2>/dev/null || echo "")"
if [[ "$REMOTE_MEM_MB" =~ ^[0-9]+$ ]] && (( REMOTE_MEM_MB <= 1000 )); then
  # 1G 规格的机器标称 1G，free 只能看到 ~894MB；其中阿里云 aegis 安全组件、
  # aliyun-assist、Ubuntu 默认服务已占掉 370MB 左右，实际可用不到 520MB。
  # 448m 会贴到天花板，384m（堆约 268MB）实测够这个应用跑。
  MEM_LIMIT=384m
  say "远端内存 ${REMOTE_MEM_MB}MB（1G 规格），容器上限设为 384m"
elif [[ "$REMOTE_MEM_MB" =~ ^[0-9]+$ ]] && (( REMOTE_MEM_MB <= 1600 )); then
  MEM_LIMIT=448m
  say "远端内存 ${REMOTE_MEM_MB}MB（小内存机器），容器上限设为 448m"
else
  MEM_LIMIT=512m
  [[ -n "$REMOTE_MEM_MB" ]] && say "远端内存 ${REMOTE_MEM_MB}MB，容器上限 512m"
fi

# 只读账号：显式给了就用，没给就**沿用远端已有的**。
# 这一条和密码不同，必须沿用：密码丢了能重新发，发给朋友/面试官的只读账号
# 一改就全失效，而它们通常是「加了就不管」的长期东西。
# 注意不能只写 echo "APP_READONLY=$APP_READONLY"（未设时是空），
# 那等于每次发版都把远端那份清掉。
if [[ -z "${APP_READONLY:-}" ]]; then
  APP_READONLY="$(ssh "$HOST" "sed -n 's/^APP_READONLY=//p' $REMOTE_ENV 2>/dev/null | head -1" || true)"
  # 不能写成 `[[ -n "$X" ]] && say ...`：X 为空时这条命令返回 1，
  # 在 set -e 下会直接终止整个脚本。用 if 才安全。
  if [[ -n "$APP_READONLY" ]]; then
    say "沿用远端已有的只读账号配置"
  fi
fi

# 游客账号与它的日额度：加了就是长期配置，发版不能清掉。
# 额度单独也要沿用：调成 10 是深思熟虑的结果，被重置回默认值等于悄悄放宽了花费。
if [[ -z "${APP_GUEST:-}" ]]; then
  APP_GUEST="$(ssh "$HOST" "sed -n 's/^APP_GUEST=//p' $REMOTE_ENV 2>/dev/null | head -1" || true)"
  if [[ -n "$APP_GUEST" ]]; then
    say "沿用远端已有的游客账号配置"
  fi
fi

if [[ -z "${APP_GUEST_DAILY_CAP:-}" ]]; then
  APP_GUEST_DAILY_CAP="$(ssh "$HOST" "sed -n 's/^APP_GUEST_DAILY_CAP=//p' $REMOTE_ENV 2>/dev/null | head -1" || true)"
  if [[ -n "$APP_GUEST_DAILY_CAP" ]]; then
    say "沿用远端已有的 APP_GUEST_DAILY_CAP=$APP_GUEST_DAILY_CAP"
  fi
fi

# 反向代理信任：**必须沿用远端值**。
# 前台现在是 Nginx（2026-12-04 备案后从 Cloudflare Tunnel 换过来），它在
# X-Forwarded-For / X-Real-IP 里写真实客户端 IP，靠 APP_TRUST_XFF=true 才取得到。
# 这一行如果被重写成 false，访客会全部记成 127.0.0.1 —— 而且不报错，只是数字从此
# 冻住，通常要过好几天才有人发现。所以和 APP_READONLY 一样：显式给了就用，没给就回读远端。
if [[ -z "${APP_TRUST_XFF:-}" ]]; then
  APP_TRUST_XFF="$(ssh "$HOST" "sed -n 's/^APP_TRUST_XFF=//p' $REMOTE_ENV 2>/dev/null | head -1" || true)"
  if [[ -n "$APP_TRUST_XFF" ]]; then
    say "沿用远端已有的 APP_TRUST_XFF=$APP_TRUST_XFF"
  fi
fi

# 语义检索的配置也必须沿用远端：.env 是每次发版整体重写的，不显式带过来
# 就等于「发一次版把 RAG 关掉一次」。2026-11-30 真丢过一次 embedding key，
# 页面上只显示「embedding 未配置」，日志里只有一条 warn —— 不报错、悄悄退化成关键词，
# 而且当天正好是靠它跑完了 8715 条回填，隔了半小时才有人发现语义搜索变味。
# 与 DEEPSEEK_API_KEY 同理：远端有的绝不能再依赖「上次手改留下的」。
env_or_remote() {
  local name="$1" fallback="${2:-}" value
  value="$(printenv "$name" 2>/dev/null || true)"
  # 本机跑时从仓库根的 .env 取（CI 的 checkout 里没有这个文件，它被 gitignore）
  if [[ -z "$value" && -f "$PROJECT_DIR/.env" ]]; then
    value="$(sed -n "s/^$name=//p" "$PROJECT_DIR/.env" | head -1)"
  fi
  if [[ -z "$value" ]]; then
    value="$(ssh "$HOST" "sed -n 's/^$name=//p' $REMOTE_ENV 2>/dev/null | head -1" 2>/dev/null || true)"
    # 提示必须走 stderr：这个函数的结果被 $() 捕获，混进 stdout 会变成 .env 里的脏值
    if [[ -n "$value" ]]; then
      say "沿用远端已有的 $name" >&2
    fi
  fi
  printf '%s' "${value:-$fallback}"
}

RAG_INDEX="$(env_or_remote APP_RAG_INDEX true)"
RAG_SEARCH="$(env_or_remote APP_RAG_SEARCH true)"
RAG_EMBED_KEY="$(env_or_remote RAG_EMBEDDING_API_KEY "")"
RAG_EMBED_BASE="$(env_or_remote RAG_EMBEDDING_BASE_URL https://api.siliconflow.cn)"
# 问答的两个新闸：远端手改过就必须留住，否则一次发版会把限流放宽回默认值
AGENT_ATTEMPT_CAP="$(env_or_remote APP_AGENT_DAILY_ATTEMPT_CAP "")"
AGENT_MAX_CONCURRENT="$(env_or_remote APP_AGENT_MAX_CONCURRENT "")"
if [[ -z "$RAG_EMBED_KEY" ]]; then
  die "没有 RAG_EMBEDDING_API_KEY，远端也没有。语义搜索会退化成关键词：在仓库 Secrets 里加 RAG_EMBEDDING_API_KEY，或本机 RAG_EMBEDDING_API_KEY=sk-xxxx $0 $HOST"
fi

say "写入远端 .env"
{
  echo "# 由 deploy.sh 生成，不要提交"
  echo "TZ=Asia/Shanghai"
  echo "DB_PATH=/app/data/news.db"
  echo "APP_AUTH=true"
  echo "APP_USER=$APP_USER_NAME"
  echo "APP_PASSWORD=$APP_PW"
  echo "APP_READONLY=${APP_READONLY:-}"
  echo "APP_GUEST=${APP_GUEST:-}"
  echo "APP_GUEST_DAILY_CAP=${APP_GUEST_DAILY_CAP:-10}"
  # 前台有 Nginx 兜着，所以默认 true；8080 只绑回环，外部伪造不了 XFF。
  # 唯一该改回 false 的场景：BIND_ADDR 临时放开到 0.0.0.0 救急。
  echo "APP_TRUST_XFF=${APP_TRUST_XFF:-true}"
  echo "BIND_ADDR=${BIND_ADDR:-127.0.0.1}"
  echo "HOST_PORT=$HOST_PORT"
  echo "MEM_LIMIT=$MEM_LIMIT"
  # 服务器只用运行镜像（见 deploy/cloud/Dockerfile.runtime 里的说明）
  echo "DOCKERFILE=deploy/cloud/Dockerfile.runtime"
  # key 已在上面读进 API_KEY（见第 3 步的注释），这里只负责写，不再回读远端文件
  echo "DEEPSEEK_API_KEY=$API_KEY"
  echo "APP_RAG_INDEX=$RAG_INDEX"
  echo "APP_RAG_SEARCH=$RAG_SEARCH"
  echo "RAG_EMBEDDING_BASE_URL=$RAG_EMBED_BASE"
  echo "RAG_EMBEDDING_API_KEY=$RAG_EMBED_KEY"
  if [[ -n "$AGENT_ATTEMPT_CAP" ]]; then
    echo "APP_AGENT_DAILY_ATTEMPT_CAP=$AGENT_ATTEMPT_CAP"
  fi
  if [[ -n "$AGENT_MAX_CONCURRENT" ]]; then
    echo "APP_AGENT_MAX_CONCURRENT=$AGENT_MAX_CONCURRENT"
  fi
} | ssh "$HOST" "cat > $REMOTE_ENV && chmod 600 $REMOTE_ENV"

# 写后自检：不校验的话，key 丢了要等到有人点「分析」报 503 才发现
WROTE_KEY_LEN="$(ssh "$HOST" "sed -n 's/^DEEPSEEK_API_KEY=//p' $REMOTE_ENV | head -1 | tr -d '\n' | wc -c" 2>/dev/null || echo 0)"
if [[ "$WROTE_KEY_LEN" -lt 20 ]]; then
  die "远端 .env 里的 DEEPSEEK_API_KEY 异常（长度 ${WROTE_KEY_LEN}），分析功能会不可用"
fi
say "远端 .env 已写入，key 长度 ${WROTE_KEY_LEN}"

# embedding key 同样要自检：它丢了不会报错，只是语义搜索悄悄退化成关键词
WROTE_EMBED_LEN="$(ssh "$HOST" "sed -n 's/^RAG_EMBEDDING_API_KEY=//p' $REMOTE_ENV | head -1 | tr -d '\n' | wc -c" 2>/dev/null || echo 0)"
if [[ "$WROTE_EMBED_LEN" -lt 20 ]]; then
  die "远端 .env 里的 RAG_EMBEDDING_API_KEY 异常（长度 ${WROTE_EMBED_LEN}），语义搜索会不可用"
fi
say "RAG_EMBEDDING_API_KEY 长度 ${WROTE_EMBED_LEN}，索引 ${RAG_INDEX} / 检索 ${RAG_SEARCH}"

# ---------- 6. 构建并启动 ----------
say "构建镜像并启动（运行镜像只拉 JRE，不跑 Maven）"
# 只用 compose v2。不兜底到 docker-compose(v1)：
# v1 在 2023 年就停止维护，新系统上都没有；兜底只会把真正的构建错误
# 变成一句 "docker-compose: command not found"，让人查错方向。
ssh "$HOST" "cd $REMOTE_DIR && docker compose up -d --build"

# ---------- 7. 等健康检查 ----------
say "等待服务健康（最多 90 秒）"
for i in $(seq 1 30); do
  code="$(ssh "$HOST" "curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$HOST_PORT/healthz" 2>/dev/null || echo 000)"
  if [[ "$code" == "200" ]]; then
    say "服务已就绪"
    break
  fi
  [[ $i -eq 30 ]] && die "90 秒仍未就绪。看日志：ssh $HOST 'cd $REMOTE_DIR && docker compose logs -f --tail=80'"
  sleep 3
done

# ---------- 8. 报告 ----------
PUBLIC_IP="${HOST#*@}"
IP_URL="http://$PUBLIC_IP:$HOST_PORT"
if [[ "$DOMAIN_READY" == "1" ]]; then
  PRIMARY_URL="https://$DOMAIN"
  SECONDARY_LINE="  本机探活：ssh 进去 curl -s localhost:$HOST_PORT/healthz（8080 已绑回环，公网只有 443）"
else
  PRIMARY_URL="$IP_URL"
  SECONDARY_LINE="  域名：$DOMAIN 未接入（DOMAIN_READY=0），此时只能走 IP，且 8080 需临时对公网开放"
fi
echo
echo "════════════════════════════════════════════"
echo "  部署完成"
echo "════════════════════════════════════════════"
echo "  访问地址：$PRIMARY_URL"
echo "$SECONDARY_LINE"
echo "  账号密码：$APP_USER_NAME / $APP_PW"
echo
echo "  直接发给同事的说明："
echo "  ─────────────────────────────────────"
echo "  财经快讯分析助手（内部工具）"
echo "  地址：$PRIMARY_URL"
echo "  账号：$APP_USER_NAME"
echo "  密码：$APP_PW"
echo "  ─────────────────────────────────────"
echo
echo "  常用命令："
echo "    看日志  ssh $HOST 'cd $REMOTE_DIR && docker compose logs -f --tail=50'"
echo "    重启    ssh $HOST 'cd $REMOTE_DIR && docker compose restart'"
echo "    查进度  TOK=\$(curl -s -X POST -u $APP_USER_NAME:$APP_PW http://$PUBLIC_IP:$HOST_PORT/api/auth/token | python3 -c 'import sys,json;print(json.load(sys.stdin)[\"accessToken\"])')"
echo "            curl -s -H \"Authorization: Bearer \$TOK\" http://$PUBLIC_IP:$HOST_PORT/api/news | python3 -m json.tool | head -20"
echo "            （密码只能换票，打业务接口要用令牌；curl -u 直连会得到 401）"
echo "            （注意：运行镜像是 JRE，里面没有 sqlite3 命令，别用 docker compose exec 查库）"
echo
