#!/bin/sh
# srstream.sh —— TCP 连接循环：仪表作为客户端主动连车机
# 用法：srstream.sh [PEER_IP] [PORT] [PER_CONN] [MAX_CONN]
#   默认 172.20.1.45 7000 0 0
#   PER_CONN=0 表示长连接不断（消除每轮断连 + sleep 1 造成的约 1 s 空窗）
SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -d "$SELF_DIR" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
PEER=${1:-172.20.1.45}
PORT=${2:-7000}
PER=${3:-0}
MAXC=${4:-0}

mkdir -p "$DIR/log" 2>/dev/null
LOG="$DIR/log/srstream.log"
log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

[ -f "$DIR/srframe.sh" ] || { log "srframe.sh missing in $DIR"; exit 1; }

# 发送端：仪表 busybox 通常自带 nc；缺了就直接报出来，别让它静默空转
NC="nc"
if ! command -v nc >/dev/null 2>&1; then
  if [ -x /bin/busybox ] && /bin/busybox nc --help >/dev/null 2>&1; then
    NC="/bin/busybox nc"
  elif [ -x /usr/bin/busybox ] && /usr/bin/busybox nc --help >/dev/null 2>&1; then
    NC="/usr/bin/busybox nc"
  else
    log "FATAL: nc not found, cannot stream"
    exit 1
  fi
fi

# 幂等：已有实例则跳过（看门狗重拉时靠这个环境变量放行）
# v2.3.0beta10：改用 /proc/<pid>/cmdline 判活 —— 仪表 ps 不输出完整 cmdline，旧 ps|grep 恒假。
if [ -z "$SRSTREAM_CHILD" ]; then
  for _d in /proc/[0-9]*; do
    _p=${_d#/proc/}
    [ "$_p" = "$$" ] && continue
    [ -r "$_d/cmdline" ] || continue
    _a=$(tr '\0' '\n' < "$_d/cmdline" 2>/dev/null | sed -n '2p')
    if [ "$_a" = "$DIR/srstream.sh" ]; then
      log "already running, skip"
      exit 0
    fi
  done
fi

# 等 D-Bus 环境就绪（最长 60 s）
i=0
while [ $i -lt 120 ]; do
  [ -f /tmp/dbus_env ] && break
  [ -n "$DBUS_SESSION_BUS_ADDRESS" ] && break
  sleep 0.5
  i=$((i + 1))
done

log "stream up: peer=$PEER:$PORT per=$PER nc=$NC"
c=0
while : ; do
  c=$((c + 1))
  log "conn#$c start -> $PEER:$PORT"
  # 一次 fork 连取 PER 帧（srframe.sh --loop），避免每帧都起一层 sh
  sh "$DIR/srframe.sh" --loop "$PER" 2>/dev/null | $NC "$PEER" "$PORT"
  log "conn#$c end"
  [ "$MAXC" -gt 0 ] && [ "$c" -ge "$MAXC" ] && break
  sleep 1
done
