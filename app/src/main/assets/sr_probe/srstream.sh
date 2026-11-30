#!/bin/sh
# 用法: srstream.sh [PEER_IP] [PORT] [PER_CONN] [MAX_CONN]
# 路径按脚本自身所在目录推导（部署目录可能降级到 /data/local/tmp 或 /tmp）
# v3 2026-11-21 (2.2.6-beta15 流畅度优化)：
#   每连一次改为调用 srframe.sh 的常驻循环模式 `-n PER`，一次 shell 进程连取 PER 帧，
#   消除原实现「每帧重启一次 shell + 每帧重扫 D-Bus 地址」的两处固定开销。
SELF=$(cd "$(dirname "$0")" 2>/dev/null && pwd)
[ -z "$SELF" ] && SELF=$(dirname "$0")
DIR=$SELF
LOG=$DIR/log
mkdir -p $DIR/log 2>/dev/null
PEER=${1:-172.20.1.45}
PORT=${2:-7000}
PER=${3:-100}
MAXC=${4:-0}

log() { echo "$(cut -c1-9 /proc/uptime) $*" >> $LOG/srstream.log; }

gen() {
  # 常驻循环：单进程内连取 PER 帧（帧耗时打点由 srframe.sh 写 log/srframe.perf）
  sh $DIR/srframe.sh -n $PER 2>/dev/null
}

c=0
while true; do
  if [ "$MAXC" != "0" ] && [ $c -ge $MAXC ]; then
    log "reached maxconn=$MAXC, stop"
    break
  fi
  c=$((c+1))
  log "conn#$c start -> $PEER:$PORT per=$PER"
  gen | nc $PEER $PORT
  log "conn#$c end"
  sleep 1
done
log "exit"
