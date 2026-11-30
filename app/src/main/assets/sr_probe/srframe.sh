#!/bin/sh
# 取 SR 精简帧到 stdout
# v3 2026-11-21 (2.2.6-beta15 流畅度优化)：
#  1) DBUS 地址一次解析后缓存落盘（$DIR/.dbus_env），仅在缓存失效时重扫；
#     重扫改为「一次 cat /proc/[0-9]*/environ」整体扫描，替代原逐 pid 起 tr+grep（原约 2N 个子进程）。
#  2) 每帧只保留 gdbus + awk 两个进程：gdbus stdout 直接管道进 awk，不再落临时文件、不再 rm。
#  3) 常驻循环模式：srframe.sh -n N 一次进程内连取 N 帧，供 srstream.sh 调用，消除每帧重启 shell。
#  4) 每帧耗时打点到 $LOG/srframe.perf（每 PERF_EVERY 帧输出一次 avg/max，单位 ms），供 FTP 回读。
# 用法: srframe.sh [-n N]   默认 -n 1（单帧，兼容旧调用）
SELF=$(cd "$(dirname "$0")" 2>/dev/null && pwd)
[ -z "$SELF" ] && SELF=$(dirname "$0")
DIR=$SELF
[ -f "$DIR/srparse.awk" ] || DIR=/data/p7assist/probe
LOG=$DIR/log
[ -d "$LOG" ] || mkdir -p "$LOG" 2>/dev/null
CACHE=$DIR/.dbus_env
ERR=$LOG/srframe.err
PERF=$LOG/srframe.perf
PERF_EVERY=${SR_PERF_EVERY:-100}

D=com.xiaopeng.DomainController.Cluster
O=/com/xiaopeng/DomainController/Cluster
P=org.freedesktop.DBus.Properties

N=1
while [ $# -gt 0 ]; do
  case "$1" in
    -n) N=$2; shift 2 ;;
    -n*) N=${1#-n}; shift ;;
    *) shift ;;
  esac
done
case "$N" in ''|*[!0-9]*) N=1 ;; esac

# 当前时间：读 /proc/uptime 折成 centisecond 整数；read 为 shell 内建，不产生子进程
now_cs() {
  IFS=. read -r _a _b _rest < /proc/uptime
  _b=${_b%% *}
  [ -z "$_a" ] && _a=0
  [ -z "$_b" ] && _b=0
  _cs=$((_a * 100 + _b))
}

# 缓存有效性：unix:path= 检查 socket 是否还在；abstract 不校验
bus_ok() {
  case "$DBUS_SESSION_BUS_ADDRESS" in
    unix:path=*)
      _p=${DBUS_SESSION_BUS_ADDRESS#unix:path=}
      _p=${_p%%,*}
      [ -n "$_p" ] && [ -S "$_p" ]
      ;;
    unix:abstract=*) [ -n "${DBUS_SESSION_BUS_ADDRESS#unix:abstract=}" ] ;;
    '') return 1 ;;
    *) return 0 ;;
  esac
}

# 缓存失效才重扫：一次 cat 全量 environ（cat/tr/grep 各起 1 次，不再逐 pid）
resolve_bus() {
  _e=$(cat /proc/[0-9]*/environ 2>/dev/null | tr '\0' '\n' | grep -m1 '^DBUS_SESSION_BUS_ADDRESS=')
  if [ -z "$_e" ]; then
    now_cs
    echo "FAIL up=$_cs bus=none resolve-empty" >> $ERR
    return 1
  fi
  DBUS_SESSION_BUS_ADDRESS=${_e#DBUS_SESSION_BUS_ADDRESS=}
  export DBUS_SESSION_BUS_ADDRESS
  printf 'DBUS_SESSION_BUS_ADDRESS=%s\n' "$DBUS_SESSION_BUS_ADDRESS" > "$CACHE" 2>/dev/null
  return 0
}

# ---- 初始化：srboot/srwatch 的 /tmp/dbus_env 仍为最高优先级，其次本目录缓存，最后才重扫 ----
[ -f /tmp/dbus_env ] && . /tmp/dbus_env 2>/dev/null
if ! bus_ok; then
  [ -f "$CACHE" ] && . "$CACHE" 2>/dev/null
fi
if ! bus_ok; then
  resolve_bus || exit 1
fi

# 取一帧：gdbus | awk 双进程；awk 无有效属性时 exit 2（srparse.awk 新增校验）
frame_once() {
  now_cs
  _t1=$_cs
  gdbus call --session --dest $D --object-path $O --method $P.GetAll $D 2>>$ERR | awk -f $DIR/srparse.awk
  _rc=$?
  now_cs
  _dt=$(( (_cs - _t1) * 10 ))
  [ "$_dt" -lt 0 ] && _dt=0
  if [ "$_rc" -ne 0 ]; then
    echo "FAIL up=$_cs bus=${DBUS_SESSION_BUS_ADDRESS:-none} gdbus-empty rc=$_rc" >> $ERR
    return 1
  fi
  return 0
}

i=0; okn=0; badn=0; failn=0
b_n=0; b_ok=0; b_sum=0; b_max=0
while [ "$i" -lt "$N" ]; do
  i=$((i + 1))
  _dt=0
  if frame_once; then
    okn=$((okn + 1))
    failn=0
    b_ok=$((b_ok + 1))
    b_sum=$((b_sum + _dt))
    [ "$_dt" -gt "$b_max" ] && b_max=$_dt
  else
    badn=$((badn + 1))
    # 连续失败 → 重扫一次（DBus 重拉/地址失效后的自愈；地址看似有效也强制重扫，防止选中错误会话）
    failn=$((failn + 1))
    if [ "$failn" -ge 3 ] || ! bus_ok; then
      DBUS_SESSION_BUS_ADDRESS=
      resolve_bus
      failn=0
    fi
  fi
  b_n=$((b_n + 1))
  if [ $((b_n % PERF_EVERY)) -eq 0 ]; then
    now_cs
    _avg=0
    [ "$b_ok" -gt 0 ] && _avg=$((b_sum / b_ok))
    echo "[perf] up=$_cs n=$b_n ok=$b_ok avg=${_avg}ms max=${b_max}ms tot_ok=$okn tot_err=$badn" >> $PERF
    b_n=0; b_ok=0; b_sum=0; b_max=0
  fi
done
if [ "$b_n" -gt 0 ]; then
  now_cs
  _avg=0
  [ "$b_ok" -gt 0 ] && _avg=$((b_sum / b_ok))
  echo "[perf] up=$_cs n=$b_n ok=$b_ok avg=${_avg}ms max=${b_max}ms tot_ok=$okn tot_err=$badn (tail)" >> $PERF
fi
exit 0
