#!/system/bin/sh
# mmstream.sh —— 小地图 JPEG 推流：仪表作为客户端主动连车机（与 srstream.sh 同款外形）
# 用法：mmstream.sh [PEER_IP] [PORT] [PER_CONN] [MAX_CONN]
#   默认 172.20.1.45 7000 0 0
#   PER_CONN=0 表示长连接不断（消除每轮断连 + sleep 造成的空窗）
#
# v2.2.11-mmsr：小地图不再走独立 7003 链路，改成与 SR 取数完全同一条链路 ——
#   同目录 /data/sr、同自启 srboot.sh、同端口 7000、车机同一个 SrReceiverService，
#   只是传输内容换成 "MMF <len>\n" + JPEG。
SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -d "$SELF_DIR" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
PEER=${1:-${MM_PEER_IP:-172.20.1.45}}
PORT=${2:-${MM_PEER_PORT:-7000}}
PER=${3:-0}
MAXC=${4:-0}

mkdir -p "$DIR/log" 2>/dev/null
LOG="$DIR/log/mmstream.log"
log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

# 日志自身轮转：超过 256 KB 截断，避免长期常驻把 /data 写满
if [ -f "$LOG" ]; then
  _SZ=$(wc -c < "$LOG" 2>/dev/null | tr -d ' ')
  case "$_SZ" in
    ''|*[!0-9]*) : ;;
    *) [ "$_SZ" -gt 262144 ] && tail -c 65536 "$LOG" > "$LOG.tmp" 2>/dev/null && mv -f "$LOG.tmp" "$LOG" ;;
  esac
fi

[ -f "$DIR/mmframe.sh" ] || { log "mmframe.sh missing in $DIR"; exit 1; }

# nc 超时（秒）：半开连接兜底，防止 --loop 0 时永久阻塞
NC_TO=${MM_NC_TIMEOUT:-8}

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
# 判据改成扫 /proc/<pid>/cmdline 的 argv[2] 精确比对：
# 仪表上的 ps 不输出完整命令行，ps|grep 既可能漏判也可能把父 shell 算进来。
mm_running() {
  _me=$$
  for _d in /proc/[0-9]*; do
    _p=${_d#/proc/}
    [ "$_p" = "$_me" ] && continue
    [ -r "$_d/cmdline" ] || continue
    _a=$(tr '\0' '\n' < "$_d/cmdline" 2>/dev/null | sed -n '2p')
    [ "$_a" = "$DIR/mmstream.sh" ] && return 0
  done
  return 1
}
if [ -z "$MMSTREAM_CHILD" ] && mm_running; then
  log "already running, skip"
  exit 0
fi

# 等 D-Bus 环境就绪（最长 60 s）：小地图取帧不依赖 D-Bus，但和 SR 同步起来能少一轮空转
i=0
while [ $i -lt 120 ]; do
  [ -f /tmp/dbus_env ] && break
  [ -n "$DBUS_SESSION_BUS_ADDRESS" ] && break
  sleep 0.5
  i=$((i + 1))
done

log "stream up: peer=$PEER:$PORT per=$PER nc=$NC nc_to=$NC_TO dir=$DIR euid=$(id -u 2>/dev/null)"
c=0
while : ; do
  c=$((c + 1))
  log "conn#$c start -> $PEER:$PORT"
  # 一次 fork 连取 PER 帧（mmframe.sh --loop），避免每帧都起一层 sh
  # -w：连接/读超时，避免车机侧半开连接（进程还在但不读）把 nc 永久挂住；
  # busybox nc 与 OpenBSD nc 都认 -w，超时秒数可用 MM_NC_TIMEOUT 覆盖。
  INTERVAL=${INTERVAL:-1} sh "$DIR/mmframe.sh" --loop "$PER" 2>>"$DIR/log/mmframe.err" | $NC -w "$NC_TO" "$PEER" "$PORT"
  log "conn#$c end"
  [ "$MAXC" -gt 0 ] && [ "$c" -ge "$MAXC" ] && break
  sleep 1
done
