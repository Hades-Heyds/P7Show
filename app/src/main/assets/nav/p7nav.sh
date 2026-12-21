#!/system/bin/sh
# VER=2.3.0beta36-2
# p7nav.sh -- 导航日志常驻推流器（P7Show v2.3.0beta36 重写）
#
# 旧版三条现场故障（12-21 19:00-19:50 实测）：
#   1) 启动时遍历 /proc 逐进程 fork tr+sed 清理残留，慢的时候十几秒才就绪；
#      看门狗 900ms 后判活失败便反复重投/重拉，形成「每 20s 重启一次」。
#   2) logcat|awk 交给 `timeout 50 nc`：50s 后 nc 被杀，但 awk/logcat 没有匹配行可写就
#      不会收到 SIGPIPE，整轮一直挂着不结束（实测挂 31 分钟），期间没有连接、没有数据。
#   3) 看门狗把「导航日志无新行」误判为流哑火：停放/巡航时导航 1 分钟才打一行，
#      脚本被周期性杀掉重拉，导航卡片长期无数据、回退成时钟。
#
# 新版做法：
#   - 只在 pid 文件上做单实例保护（O(1)，不扫 /proc）；
#   - 短轮次：每轮 `timeout 4 logcat -T now | awk 过滤 | nc 127.0.0.1 PORT`，
#     logcat 4s 到点退出 → awk EOF 退出 → nc stdin EOF 立刻退出（实测 rc=0），
#     轮次不会挂死；导航行在轮内到达即写即 flush（延迟 <0.5s），轮间只留 0.2s；
#   - 导航停放时 60s 才一条也不会被判哑火：脚本自己持续重连，进程活着就在工作；
#   - App 重启后下一轮（≤4s）自动连上新进程，无需看门狗重启脚本。
#
# 用法: sh p7nav.sh [PORT]
DIR=/data/local/tmp/p7nav
PORT=${1:-17667}
PIDF=$DIR/nav.pid
LOG=$DIR/nav.log
KEYS='updateNaviInfo data=|updateNaviStop|link left distance|playTTS:|onStopNavi|exitNavi|onShowNaviManeuver'
HOST=127.0.0.1
ROUND=4
mkdir -p "$DIR" 2>/dev/null
log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

# ---- 单实例保护：pid 文件 + /proc/<pid>/cmdline 校验（不扫全 /proc） ----
me=$$
if [ -f "$PIDF" ]; then
  old=$(cat "$PIDF" 2>/dev/null)
  if [ -n "$old" ] && [ "$old" != "$me" ] && [ -r "/proc/$old/cmdline" ]; then
    a=$(tr '\0' '\n' < "/proc/$old/cmdline" 2>/dev/null | sed -n '2p')
    [ "$a" = "$DIR/p7nav.sh" ] && exit 0
  fi
fi
echo "$me" > "$PIDF"
trap 'rm -f "$PIDF"' EXIT

# ---- 工具探测 ----
if command -v nc >/dev/null 2>&1; then NC="nc"
elif [ -x /system/bin/toybox ]; then NC="/system/bin/toybox nc"
else log "FATAL: nc missing"; exit 1
fi
if command -v timeout >/dev/null 2>&1; then TO="timeout"
elif [ -x /system/bin/toybox ]; then TO="/system/bin/toybox timeout"
else log "FATAL: timeout missing"; exit 1
fi
if command -v awk >/dev/null 2>&1; then AWK="awk"
elif [ -x /system/bin/toybox ]; then AWK="/system/bin/toybox awk"
else log "FATAL: awk missing"; exit 1
fi
FFL=0
if echo x | $AWK '{print; fflush()}' >/dev/null 2>&1; then FFL=1; fi

tv() { date '+%m-%d %H:%M:%S.000'; }
VF="-v epoch"
if ! logcat -v epoch -d -t 1 >/dev/null 2>&1; then VF="-v time"; fi

log "start pid=$me port=$PORT nc=$NC to=$TO awk=$AWK ffl=$FFL fmt=$VF round=${ROUND}s"
n=0
while :; do
  n=$((n + 1))
  # 轮次起点取当前整秒（.000）：与上一轮尾有 <1s 重叠，重复行由 App 幂等解析，绝不丢行
  START=$(tv)
  {
    $TO $ROUND logcat $VF -T "$START" 2>/dev/null | $AWK -v ke="$KEYS" -v fl="$FFL" '
      BEGIN { m = split(ke, k, "|"); for (i = 1; i <= m; i++) K[i] = k[i] }
      { for (i = 1; i <= m; i++) { if (index($0, K[i]) > 0) { print; if (fl == 1) fflush(); break } } }
    '
    # 心跳：每轮末尾（约 4s 一次）输出一行，App 侧据此区分「脚本活着但暂无导航日志」与「推流断了」
    echo "$(date '+%s').000  0 0 I P7NAV: hb"
  } | $NC $HOST $PORT
  if [ $((n % 15)) -eq 1 ]; then log "round#$n rc=$?"; fi
  sleep 0.2
done
