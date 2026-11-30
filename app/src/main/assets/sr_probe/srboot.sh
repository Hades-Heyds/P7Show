#!/bin/sh
# SR 链路开机自启引导（幂等）
# 说明：所有路径按脚本自身所在目录推导，不再硬编码 /data/p7assist，
#       以适配部署目录降级到 /data/local/tmp 或 /tmp 的情况。
SELF=$(cd "$(dirname "$0")" 2>/dev/null && pwd)
[ -z "$SELF" ] && SELF=$(dirname "$0")
P=$SELF
LOG=$P/log/boot.log
mkdir -p $P/log 2>/dev/null
SRS=$P/srstream.sh
PEER_IP=${1:-172.20.1.45}
PEER_PORT=${2:-7000}
PER_CONN=${3:-100}

log() { echo "$(date '+%F %T') [srboot] $*" >> $LOG; }

# --- 0. 前置检查：脚本不存在直接退出，绝不阻塞开机 ---
if [ ! -f "$SRS" ]; then
    log "srstream.sh 不存在（$P），跳过"
    exit 0
fi

# --- 1. 权限兜底：重装覆盖后 FTP/RPC 落 644，这里强制转 755 ---
chmod 755 $P/srparse.awk $P/srframe.sh $P/srstream.sh $P/srboot.sh $P/srwatch.sh 2>/dev/null

# --- 2. 幂等：已有实例则不重复拉起 ---
# 用 [s]rstream 规避 grep 自身匹配
if ps | grep -q '[s]rstream\.sh'; then
    log "srstream 已在运行（pid=$(ps | grep '[s]rstream\.sh' | head -1 | awk '{print $1}')），跳过"
    exit 0
fi

# --- 3. 等 D-Bus 环境就绪 ---
# /tmp 为 tmpfs，重启后 dbus_env 被清空，需等 ECluster/car_service 重新生成
# 最多等 60 s（120 x 0.5s），超时仍尝试拉起（CarService 可能较慢）
n=0
while [ ! -f /tmp/dbus_env ] && [ $n -lt 120 ]; do
    sleep 0.5
    n=$((n+1))
done

if [ -f /tmp/dbus_env ]; then
    log "dbus_env 就绪，等待 $((n/2))s"
else
    log "等待 dbus_env 超时 60s，仍尝试拉起"
fi

# --- 4. 拉起推流（setsid 脱离父 shell，p7boot.sh 退出后仍存活）---
setsid sh $SRS $PEER_IP $PEER_PORT $PER_CONN 0 >>$P/log/srstream.out 2>&1 </dev/null &
log "srstream started pid=$! -> $PEER_IP:$PEER_PORT (dir=$P)"

# --- 5. 看门狗（可选，脚本存在才起）---
if [ -f "$P/srwatch.sh" ] && ! (ps | grep -q '[s]rwatch\.sh'); then
    setsid sh $P/srwatch.sh >>$P/log/srwatch.log 2>&1 </dev/null &
    log "srwatch started pid=$!"
fi

exit 0
