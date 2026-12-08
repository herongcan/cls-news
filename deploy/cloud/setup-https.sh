#!/usr/bin/env bash
#
# 一键把 cls-news 接到 443（Nginx 反代 + Let's Encrypt）。
#
# 幂等：可以在同一台机器上反复跑。证书已存在就跳过签发，只重装配置并 reload。
#
#   sudo DOMAIN=news.herongcan.icu EMAIL=you@example.com ./deploy/cloud/setup-https.sh
#
# 前置条件（脚本会检查，不满足就别往下跑）：
#   1. 域名 A 记录已指向本机公网 IP，且 Cloudflare 侧是「仅 DNS」（灰云）。
#      代理开着时 http-01 挑战会被 CF 边缘接走，certbot 拿不到文件。
#   2. 阿里云安全组入方向已放行 80 和 443。
#   3. 应用已在 8080 上跑起来（docker compose ps 是 healthy）。
#
# 不传 EMAIL 也能签发，但收不到到期提醒，走的是 --register-unsafely-without-email。

set -euo pipefail

DOMAIN="${DOMAIN:-news.herongcan.icu}"
APP_PORT="${APP_PORT:-8080}"
CONF_SRC="$(cd "$(dirname "$0")" && pwd)/nginx/cls-news.conf"
WEBROOT=/var/www/certbot
NGINX_SITE=/etc/nginx/sites-available/cls-news.conf
CERT_DIR="/etc/letsencrypt/live/$DOMAIN"

log() { printf '\n\033[1m==> %s\033[0m\n' "$*"; }
die() { printf '\033[31m[失败] %s\033[0m\n' "$*" >&2; exit 1; }

[ "$(id -u)" -eq 0 ] || die "需要 root：sudo $0"
[ -f "$CONF_SRC" ] || die "找不到 $CONF_SRC"

log "检查解析与端口"
MYIP=$(curl -s --max-time 5 https://api.ipify.org || true)
DNSIP=$(getent hosts "$DOMAIN" | awk '{print $1}' | head -1 || true)
echo "本机公网 IP: ${MYIP:-取不到}"
echo "$DOMAIN → ${DNSIP:-解析不到}"
if [ -n "$MYIP" ] && [ -n "$DNSIP" ] && [ "$MYIP" != "$DNSIP" ]; then
  die "$DOMAIN 没有指向本机（$DNSIP ≠ $MYIP）。先在 DNS 里把隧道记录换成 A 记录，并关掉 CF 代理。"
fi
curl -sf -o /dev/null --max-time 3 "http://127.0.0.1:${APP_PORT}/healthz" \
  || die "127.0.0.1:${APP_PORT}/healthz 不通，先把容器拉起来：docker compose up -d"

log "安装 nginx / certbot"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq nginx certbot >/dev/null
mkdir -p "$WEBROOT" /etc/letsencrypt/renewal-hooks/deploy
systemctl enable --now nginx >/dev/null
rm -f /etc/nginx/sites-enabled/default

# 续期后 nginx 不会自动读新证书（它把文件读在内存里），必须 reload。
HOOK=/etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh
if [ ! -f "$HOOK" ]; then
  printf '#!/bin/sh\nsystemctl reload nginx\n' > "$HOOK"
  chmod +x "$HOOK"
fi
systemctl enable --now certbot.timer >/dev/null 2>&1 || true

if [ ! -f "$CERT_DIR/fullchain.pem" ]; then
  log "首次签发证书（此时还没有 443，先起一个只跑 80 的临时站点）"
  # 全量配置引用了还不存在的证书，nginx -t 会直接失败。
  # 所以先用最小配置把 80 和 acme 路径撑起来，签完再换正式配置。
  cat > /etc/nginx/sites-enabled/cls-news-bootstrap.conf <<EOF
server {
    listen 80;
    server_name $DOMAIN;
    location /.well-known/acme-challenge/ { root $WEBROOT; }
    location / { proxy_pass http://127.0.0.1:$APP_PORT; }
}
EOF
  nginx -t
  systemctl reload nginx

  EMAIL_ARGS=(--register-unsafely-without-email)
  [ -n "${EMAIL:-}" ] && EMAIL_ARGS=(--email "$EMAIL")

  certbot certonly --webroot -w "$WEBROOT" -d "$DOMAIN" \
    --agree-tos --no-eff-email --non-interactive "${EMAIL_ARGS[@]}"

  rm -f /etc/nginx/sites-enabled/cls-news-bootstrap.conf
else
  log "证书已存在，跳过签发"
fi

log "安装站点配置"
install -m 644 "$CONF_SRC" "$NGINX_SITE"
ln -sfn "$NGINX_SITE" /etc/nginx/sites-enabled/cls-news.conf
nginx -t
systemctl reload nginx

log "验收"
curl -s -o /dev/null -w 'http  → %{http_code}（应为 301）\n' "http://$DOMAIN/" || true
curl -s -o /dev/null -w 'https → %{http_code}（应为 401，说明鉴权生效）\n' "https://$DOMAIN/api/status" || true
curl -s -o /dev/null -w 'healthz → %{http_code}（应为 200）\n' "https://$DOMAIN/healthz" || true
echo
echo "证书到期时间："
openssl x509 -in "$CERT_DIR/fullchain.pem" -noout -dates
echo
echo "剩余待办："
echo "  1. 安全组关掉 8080（现在只有 Nginx 该对外）"
echo "  2. .env 里加 APP_TRUST_XFF=true 并 docker compose up -d，否则访客统计里全是 127.0.0.1"
echo "  3. beian.gov.cn 办公安联网备案（站点可访问后 30 日内）"
