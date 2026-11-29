#!/usr/bin/env bash
# 把 data/news.db 快照到 Navicat 沙箱容器里，供 App Store 版 Navicat 只读浏览。
# 沙箱只允许访问用户手选的文件，且 WAL 库需要同目录 -wal/-shm，所以不能直接连活库。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${DB_PATH:-$ROOT/data/news.db}"
DEST_DIR="$HOME/Library/Containers/com.navicat.NavicatPremium/Data/Documents"
DEST="$DEST_DIR/cls-news-live.db"

[ -f "$SRC" ] || { echo "找不到数据库：$SRC" >&2; exit 1; }
mkdir -p "$DEST_DIR"

sqlite3 "$SRC" "pragma wal_checkpoint(TRUNCATE);" >/dev/null 2>&1 || true
rm -f "$DEST" "$DEST-wal" "$DEST-shm"
sqlite3 "$SRC" "VACUUM INTO '$DEST'"

echo "已刷新：$DEST"
echo "条数：$(sqlite3 "$DEST" 'select count(*) from news;')  模式：$(sqlite3 "$DEST" 'pragma journal_mode;')"
echo "在 Navicat 里断开该连接再重连即可看到新数据。"
