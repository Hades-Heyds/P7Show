#!/bin/sh
# srmon.sh —— 事件驱动版 SR 取数（P1 原型）
#
# 与现有 srstream.sh + srframe.sh 的区别：
#   - GetAll 只在每次连接建立时跑一次（建初值），之后不再全量拉取
#   - 用 `gdbus monitor` 常驻订阅 PropertiesChanged，属性一变就组帧
#   - 不每 100 帧断连，没有周期性 1 s 空窗
#   预期：1.3~2.5 fps  →  8~10 fps，端到端延迟从 ~2 s 降到 <300 ms
#
# 用法：srmon.sh [PEER_IP] [PORT]        默认 172.20.1.45 7000
# 并行验证：不要替换现有链路，另起一个端口/进程跑，对比两边帧率后再切换。

SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -f "$SELF_DIR/srmon.awk" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
[ -d "$DIR/log" ] || mkdir -p "$DIR/log" 2>/dev/null

PEER=${1:-172.20.1.45}
PORT=${2:-7000}
LOG="$DIR/log/srmon.log"
log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

# ---- D-Bus 会话地址：优先缓存，扫 /proc 只作为最后手段 ----
CACHE="$DIR/.dbus_env"
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ] && [ -f "$CACHE" ]; then
  . "$CACHE" 2>/dev/null
fi
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ] && [ -f /tmp/dbus_env ]; then
  . /tmp/dbus_env 2>/dev/null
fi
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ]; then
  for p in /tmp/dbus-*; do
    if [ -S "$p" ]; then
      DBUS_SESSION_BUS_ADDRESS="unix:path=$p"
      break
    fi
  done
fi
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ]; then
  for f in /proc/[0-9]*/environ; do
    v=$(tr '\0' '\n' < "$f" 2>/dev/null | grep -m1 '^DBUS_SESSION_BUS_ADDRESS=')
    if [ -n "$v" ]; then
      export "$v"
      break
    fi
  done
fi
if [ -n "$DBUS_SESSION_BUS_ADDRESS" ]; then
  printf 'DBUS_SESSION_BUS_ADDRESS=%s\nexport DBUS_SESSION_BUS_ADDRESS\n' \
    "$DBUS_SESSION_BUS_ADDRESS" > "$CACHE" 2>/dev/null
fi

if ! command -v gdbus >/dev/null 2>&1; then
  log "FATAL: gdbus missing"
  exit 1
fi

NC="nc"
if ! command -v nc >/dev/null 2>&1; then
  if [ -x /bin/busybox ]; then NC="/bin/busybox nc"; else log "FATAL: nc missing"; exit 1; fi
fi

DEST=com.xiaopeng.DomainController.Cluster
OBJ=/com/xiaopeng/DomainController/Cluster

# 幂等：看门狗重拉时用 SRMON_CHILD 放行
# v2.3.0beta10：改用 /proc/<pid>/cmdline 判活 —— 仪表 ps 不输出完整 cmdline，旧 ps|grep 恒假。
if [ -z "$SRMON_CHILD" ]; then
  for _d in /proc/[0-9]*; do
    _p=${_d#/proc/}
    [ "$_p" = "$$" ] && continue
    [ -r "$_d/cmdline" ] || continue
    _a=$(tr '\0' '\n' < "$_d/cmdline" 2>/dev/null | sed -n '2p')
    if [ "$_a" = "$DIR/srmon.sh" ]; then
      log "already running, skip"
      exit 0
    fi
  done
fi

log "monitor up: peer=$PEER:$PORT nc=$NC"
c=0
while : ; do
  c=$((c + 1))
  log "conn#$c start"
  {
    # 初值：这一步仍然要 300~500 ms，但每个连接只做一次
    gdbus call --session --dest "$DEST" --object-path "$OBJ" \
      --method org.freedesktop.DBus.Properties.GetAll "$DEST" 2>>"$DIR/log/srmon.err"
    # 增量：常驻订阅，属性变化 → awk 组帧
    gdbus monitor --session --dest "$DEST" --object-path "$OBJ" 2>>"$DIR/log/srmon.err"
  } | awk -f "$DIR/srmon.awk" 2>&1 1>/dev/null | $NC "$PEER" "$PORT"
  log "conn#$c end"
  sleep 1
done
