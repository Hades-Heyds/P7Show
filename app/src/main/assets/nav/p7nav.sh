#!/system/bin/sh
# VER=2.3.0beta12
# p7nav.sh -- 导航日志常驻推流器（P7Show v2.2.25-beta69）
#
# 治本改动（针对 beta65 三条硬故障）：
#  1) logcat 加 -T <本轮起点>：只推本轮之后的增量行，不再从环形缓冲区头部
#     全量回放。现场实测：无 -T 时 3 秒产出 57,688,895 B / 403,281 行，
#     管道瞬间顶死；加 -T 后 5 秒 9,350 B / 80 行。
#  2) nc 套 timeout：到点必杀读端，logcat/awk 收 SIGPIPE 退出，
#     整链干净回收，不再每轮泄漏一组 sh+nc+awk（现场曾泄漏 7 组、6 条 nc 抢占端口）。
#  3) 启动前清理同名残留，保证 17667 上永远只有一条推流。
#
# 用法: sh p7nav.sh [PORT]
DIR=/data/local/tmp/p7nav
PORT=${1:-17667}
PIDF=$DIR/nav.pid
LOG=$DIR/nav.log
KEYS='updateNaviInfo data=|updateNaviStop|link left distance|playTTS:|onStopNavi|exitNavi|onShowNaviManeuver'
HOST=127.0.0.1
# nc 单轮寿命（秒）。到点强杀，靠 SIGPIPE 回收整条管道。
NCLIFE=50
mkdir -p "$DIR" 2>/dev/null
log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

# ---- 单实例保护：pid 文件 + /proc/<pid>/cmdline 校验 ----
me=$$
if [ -f "$PIDF" ]; then
  old=$(cat "$PIDF" 2>/dev/null)
  if [ -n "$old" ] && [ "$old" != "$me" ] && [ -r "/proc/$old/cmdline" ]; then
    a=$(tr '\0' '\n' < "/proc/$old/cmdline" 2>/dev/null | sed -n '2p')
    [ "$a" = "$DIR/p7nav.sh" ] && { log "already running pid=$old"; exit 0; }
  fi
fi
echo "$me" > "$PIDF"

# ---- 清理历史残留（上一版泄漏下来的实例），避免多路抢端口 ----
# v2.3.0beta12：只扫 /proc 且 argv[1] 恰为本脚本路径，排除自身与父进程；
# 旧 `ps -ef | case *p7nav.sh*` 会误杀命令行里含脚本路径的 adb 判活/启动包装进程。
for c in /proc/[0-9]*; do
  p=${c#/proc/}
  [ "$p" = "$me" ] && continue
  [ "$p" = "$PPID" ] && continue
  [ -r "$c/cmdline" ] || continue
  a=$(tr '\0' '\n' < "$c/cmdline" 2>/dev/null | sed -n '2p')
  if [ "$a" = "$DIR/p7nav.sh" ]; then
    kill -9 "$p" 2>/dev/null && log "cleaned stale pid=$p"
  fi
done
for c in /proc/[0-9]*; do
  p=${c#/proc/}
  [ "$p" = "$me" ] && continue
  cl=$(tr '\0' ' ' < "$c/cmdline" 2>/dev/null)
  case "$cl" in
    *"nc 127.0.0.1 $PORT"*) kill -9 "$p" 2>/dev/null && log "cleaned stale nc pid=$p" ;;
  esac
done

# ---- nc 探测 ----
NC=""
if command -v nc >/dev/null 2>&1; then NC="nc"
elif /system/bin/toybox nc 2>&1 | grep -q -i usage; then NC="/system/bin/toybox nc"
elif [ -x /system/bin/toybox ]; then NC="/system/bin/toybox nc"
else log "FATAL: nc missing"; rm -f "$PIDF"; exit 1
fi

# ---- timeout 探测：没有 timeout 就无法保证读端寿命，直接拒绝启动 ----
if ! command -v timeout >/dev/null 2>&1; then
  if [ -x /system/bin/toybox ]; then TO="/system/bin/toybox timeout"
  else log "FATAL: timeout missing (refuse to run, would leak)"; rm -f "$PIDF"; exit 1
  fi
else
  TO="timeout"
fi

# ---- 行过滤引擎：awk 可逐行 flush；grep 会攒满 4KB 才吐 ----
AWK=""
if command -v awk >/dev/null 2>&1; then AWK="awk"
elif [ -x /system/bin/toybox ]; then AWK="/system/bin/toybox awk"
fi
# v2.3.0beta12：探测 awk 是否支持 fflush()，不支持则不调用（避免整条 awk 报错无输出）
FFL=0
if [ -n "$AWK" ] && echo x | $AWK '{print; fflush()}' >/dev/null 2>&1; then FFL=1; fi

# ---- logcat 格式与 -T 支持探测 ----
tv() { date '+%m-%d %H:%M:%S.000'; }
VF="-v epoch"
if ! logcat -v epoch -d -t 1 >/dev/null 2>&1; then
  VF="-v time"
  log "WARN: logcat -v epoch unsupported, fallback to -v time"
fi
if ! logcat $VF -T "$(tv)" -d -t 1 >/dev/null 2>&1; then
  log "FATAL: logcat -T unsupported (refuse to run, would replay full buffer)"
  rm -f "$PIDF"
  exit 1
fi

log "start pid=$me port=$PORT nc=$NC to=$TO awk=${AWK:-none} fmt=$VF life=${NCLIFE}s"
n=0
while :; do
  n=$((n + 1))
  # 本轮起点：从现在开始，只取之后产生的行
  START=$(tv)
  log "conn#$n begin start=$START"
  if [ -n "$AWK" ]; then
    logcat $VF -T "$START" 2>/dev/null | $AWK -v ke="$KEYS" -v fl="$FFL" '
      BEGIN { n = split(ke, k, "|"); for (i = 1; i <= n; i++) K[i] = k[i] }
      { for (i = 1; i <= n; i++) { if (index($0, K[i]) > 0) { print; if (fl == 1) fflush(); break } } }
    ' | $TO $NCLIFE $NC $HOST $PORT
  else
    logcat $VF -T "$START" 2>/dev/null | grep --line-buffered -E "$KEYS" | $TO $NCLIFE $NC $HOST $PORT
  fi
  log "conn#$n end rc=$?"
  sleep 1
done
