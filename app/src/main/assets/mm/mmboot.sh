#!/system/bin/sh
# mmboot.sh v32 —— mmgrab 守护（帧新鲜度看护 / ECluster 变更重启 / 就绪自适应轮询）
#
# 与 v31 的差异：
#   * 新鲜度窗口改为 max(30, HB*INTERVAL*3) 秒（v31 下限误设 8s，静态画面易误杀）
#   * 新鲜度双判据：push.log 末行 PUSH 计数（主）+ live.jpg mtime（兜底/免误杀）
#   * ECluster 未就绪阶段轮询 5s，就绪后看护周期 15s（v31 全程 5s，常驻唤醒偏频）
#   * ECluster PID 变化（重启）立即重拉 mmgrab，避免旧基址空转
#   * chmod 只在首次启动做一次，之后不再重复
#
# 用法：sh mmboot.sh [--status]

D=${MMDIR:-/data/p7assist}
P=${MMPROBE:-$D/probe}
L=${MMLOG:-$D/log}
CONF=$P/mmconf
LOG=$L/mmboot.log
GRAB=$P/mmgrab.sh
PLOG=$L/push.log
LIVE=$L/live.jpg

CHK_WAIT=${CHK_WAIT:-5}     # ECluster 未就绪阶段轮询（秒）
CHK=${CHK:-15}              # ECluster 就绪后的看护周期（秒）
HB=${HB:-5}
INTERVAL=${INTERVAL:-0.2}
[ -f "$CONF" ] && . "$CONF" 2>/dev/null

# INTERVAL 支持小数，用 centisecond 整数运算，避免依赖 awk/bc
ic_of() {
  _v=$1
  _i=${_v%.*}
  case "$_v" in
    *.*) _f=${_v#*.} ;;
    *) _f=0 ;;
  esac
  [ -z "$_i" ] && _i=0
  while [ ${#_f} -gt 2 ]; do _f=${_f%?}; done
  while [ ${#_f} -lt 2 ]; do _f=${_f}0; done
  IC=$((_i * 100 + _f))
  [ $IC -lt 10 ] && IC=10
}
ic_of "$INTERVAL"

# 允许的“无新帧”窗口：max(30, HB*INTERVAL*3) 秒
STALE_CS=$(( HB * IC * 3 ))
[ $STALE_CS -lt 3000 ] && STALE_CS=3000
STALE_S=$(( STALE_CS / 100 ))
# 连续多少个看护周期无新帧判定卡死（至少 2 个周期）
K=$(( STALE_CS / (CHK * 100) ))
[ $K -lt 2 ] && K=2

log() { echo "[$(date +%H:%M:%S 2>/dev/null)] $*" >> "$LOG" 2>/dev/null; }

running() {
  [ -f "$GRAB" ] || return 1
  ps 2>/dev/null | grep -F "$GRAB" | grep -v grep >/dev/null 2>&1
}

killgrab() {
  _p=$(ps 2>/dev/null | grep -F "$GRAB" | grep -v grep | awk '{print $1}')
  [ -n "$_p" ] && kill -9 $_p 2>/dev/null
  sleep 1
}

startgrab() {
  if [ ! -f "$GRAB" ]; then
    log "start skip: $GRAB missing"
    return 1
  fi
  [ -x "$GRAB" ] || chmod 755 "$GRAB" 2>/dev/null
  setsid sh "$GRAB" >> "$L/mmgrab.out.log" 2>&1 < /dev/null &
  log "start mmgrab pid=$! ecluster=${PID:-none} interval=$INTERVAL hb=$HB"
  return 0
}

# push.log 每行一条 PUSH c=<n>，直接取末行计数（单次 fork）
pushcount() {
  [ -f "$PLOG" ] || { echo ""; return; }
  _l=$(tail -1 "$PLOG" 2>/dev/null)
  case "$_l" in
    *"PUSH c="*)
      _c=${_l##*PUSH c=}
      echo "${_c%% *}"
      ;;
    *) echo "" ;;
  esac
}

# live.jpg 距今秒数（空串表示不可用）
live_age() {
  [ -f "$LIVE" ] || { echo ""; return; }
  _n=$(date +%s 2>/dev/null)
  [ -z "$_n" ] && { echo ""; return; }
  _m=$(stat -c %Y "$LIVE" 2>/dev/null)
  case "$_m" in
    ''|*[!0-9]*) echo ""; return ;;
  esac
  echo $((_n - _m))
}

if [ "$1" = "--status" ]; then
  _p=$(ps 2>/dev/null | grep -F "$GRAB" | grep -v grep | awk '{print $1}')
  echo "STATUS mmgrab=${_p:-none} ecluster=$(pidof ECluster 2>/dev/null) push=$(pushcount) age=$(live_age) stale_s=$STALE_S k=$K chk=$CHK chk_wait=$CHK_WAIT interval=$INTERVAL hb=$HB"
  exit 0
fi

mkdir -p "$L" 2>/dev/null
[ -f "$GRAB" ] || { log "exit: grab missing"; exit 1; }

# 单实例
if [ "$(ps 2>/dev/null | grep -F "$P/mmboot.sh" | grep -v grep | wc -l)" -gt 1 ]; then
  log "exit: already running"
  exit 0
fi
chmod 755 "$GRAB" 2>/dev/null

log "BOOT v32 chk=$CHK chk_wait=$CHK_WAIT stale_s=$STALE_S k=$K interval=$INTERVAL hb=$HB"

LASTPID=""
LASTC=""
MISS=0
while :; do
  PID=$(pidof ECluster 2>/dev/null)
  [ -n "$PID" ] && PID=${PID%% *}
  if [ -z "$PID" ]; then
    # ECluster 未就绪：不判新鲜度，快速轮询等它起来
    MISS=0
    sleep $CHK_WAIT
    continue
  fi
  if ! running; then
    startgrab
    LASTPID=$PID
    LASTC=""
    MISS=0
    sleep $CHK_WAIT
    continue
  fi
  if [ -n "$LASTPID" ] && [ "$LASTPID" != "$PID" ]; then
    log "ecluster pid changed $LASTPID -> $PID, restart mmgrab"
    killgrab
    startgrab
    LASTPID=$PID
    LASTC=""
    MISS=0
    sleep $CHK_WAIT
    continue
  fi
  LASTPID=$PID

  # 帧新鲜度：PUSH 计数停滞且 live.jpg 也过期，才累计一次静默
  CUR=$(pushcount)
  AGE=$(live_age)
  if [ -n "$CUR" ]; then
    if [ -n "$LASTC" ] && [ "$CUR" = "$LASTC" ]; then
      if [ -n "$AGE" ] && [ "$AGE" -le "$STALE_S" ]; then
        MISS=0
      else
        MISS=$((MISS + 1))
      fi
    else
      MISS=0
    fi
    LASTC=$CUR
  else
    # push.log 缺失/不可读：退回 live.jpg mtime 单判据
    if [ -n "$AGE" ] && [ "$AGE" -le "$STALE_S" ]; then
      MISS=0
    else
      MISS=$((MISS + 1))
    fi
  fi

  if [ "$MISS" -ge "$K" ]; then
    log "stale: no new frame ~$((MISS * CHK))s (k=$K stale_s=$STALE_S push=${LASTC:-none} age=${AGE:-none}), restart mmgrab"
    killgrab
    startgrab
    LASTC=""
    MISS=0
  fi
  sleep $CHK
done
