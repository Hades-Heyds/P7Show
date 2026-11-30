#!/bin/sh
# srstream 看门狗：进程消失则重拉（30s 周期）
# 路径按脚本自身所在目录推导（部署目录可能降级到 /data/local/tmp 或 /tmp）
SELF=$(cd "$(dirname "$0")" 2>/dev/null && pwd)
[ -z "$SELF" ] && SELF=$(dirname "$0")
P=$SELF
LOG=$P/log/srwatch.log
mkdir -p $P/log 2>/dev/null
SRS=$P/srstream.sh

log() { echo "$(date '+%F %T') $*" >> $LOG; }

# 自身单实例保护
if [ $$ -ne $(ps | grep '[s]rwatch\.sh' | head -1 | awk '{print $1}') ]; then
    exit 0
fi

log "watchdog started pid=$$"

while true; do
    sleep 30
    if ! ps | grep -q '[s]rstream\.sh'; then
        if [ -f /tmp/dbus_env ]; then
            setsid sh $SRS 172.20.1.45 7000 100 0 >>$P/log/srstream.out 2>&1 </dev/null &
            log "srstream 消失，已重拉 pid=$!"
        else
            log "srstream 消失，但 dbus_env 未就绪，下轮再试"
        fi
    fi
done
