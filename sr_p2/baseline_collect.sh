#!/system/bin/sh
# baseline_collect.sh — 仪表侧旧链路基准采集（srframe.sh 直采）
#
# 用途：
#   1) 阶段 A 逐字节对照的黄金样本（内容基准）
#   2) 旧链路单帧耗时基准（性能基准）
#
# 执行（仪表 root；必须 setsid 后台，30510 RPC 读超时 20s 会截断前台长任务）：
#   setsid sh /data/p7assist/probe/baseline_collect.sh >/dev/null 2>&1 &
#   约 (3×100 帧 × 0.4~0.7s) + 10s ≈ 3~4 分钟，完成后读 log
#
# 产物：
#   /data/p7assist/probe/baseline_<TAG>.a.txt / .b.txt / .c.txt
#   /data/p7assist/probe/baseline_<TAG>.log
#
# 注意：本脚本第一步会 kill srwatch.sh 与全部 srstream.sh。
#   srwatch 每 30s 会把 srstream 重新拉起，所以必须先杀 watch 再杀 stream，
#   且采集期间不要重启仪表（p7boot.sh 会把 srwatch 拉回来抢 7000）。

D=/data/p7assist/probe
TAG=${1:-$(date +%Y%m%d-%H%M%S)}
LOG=$D/baseline_$TAG.log
FRAMES=${FRAMES:-100}
SRF=$D/srframe.sh

log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

log "== baseline_collect start tag=$TAG frames=$FRAMES srframe=$SRF =="

if [ ! -x "$SRF" ] && [ ! -f "$SRF" ]; then
    log "FATAL srframe.sh 不存在：$SRF"
    exit 1
fi

# --- 阶段 0：清场，避免 7000 侧争用与 D-Bus 并发污染计时 ---
for p in $(ps | grep '[s]rwatch\.sh' | awk '{print $1}'); do
    kill "$p" 2>/dev/null; log "kill srwatch pid=$p"
done
for p in $(ps | grep '[s]rstream\.sh' | awk '{print $1}'); do
    kill "$p" 2>/dev/null; log "kill srstream pid=$p"
done
sleep 1
LEFT=$(ps | grep -E '[s]rstream\.sh|[s]rwatch\.sh')
if [ -n "$LEFT" ]; then
    log "WARN 仍有残留进程（下面的计时数据不可信）："
    echo "$LEFT" >> "$LOG"
fi

# --- 阶段 1：内容基准，三组 × FRAMES 帧 ---
for g in a b c; do
    f="$D/baseline_$TAG.$g.txt"
    t0=$(date +%s)
    sh "$SRF" -n "$FRAMES" > "$f" 2>>"$LOG"
    rc=$?
    t1=$(date +%s)
    lines=$(wc -l < "$f" 2>/dev/null); [ -z "$lines" ] && lines=-1
    tf=$(grep -c '^T=' "$f" 2>/dev/null); [ -z "$tf" ] && tf=-1
    if command -v md5sum >/dev/null 2>&1; then
        md5=$(md5sum "$f" 2>/dev/null | awk '{print $1}')
    elif command -v md5 >/dev/null 2>&1; then
        md5=$(md5 "$f" 2>/dev/null | awk '{print $NF}')
    else
        md5=unavailable
    fi
    log "group=$g rc=$rc lines=$lines frames=$tf elapsed=$((t1 - t0))s md5=$md5 file=$f"
done

# --- 阶段 2：旧链路单帧耗时基准（20 帧均值，秒级计时精度 ±1s，仅用于量级判断）---
t0=$(date +%s)
i=0
while [ "$i" -lt 20 ]; do
    sh "$SRF" -n 1 >/dev/null 2>&1
    i=$((i + 1))
done
t1=$(date +%s)
EL=$((t1 - t0))
log "perf_old: 20 frames elapsed=${EL}s avg=$((EL * 1000 / 20))ms/frame (±50ms 计时精度)"

# --- 阶段 3：留档，便于对照时排除历史残留 ---
if [ -f "$D/srlive.txt" ]; then
    log "note: srlive.txt 存在，size=$(wc -c < "$D/srlive.txt") 行数=$(wc -l < "$D/srlive.txt")，"
    log "      该文件为 11-20 调试残留，不参与本次对照；建议 mv 归档留证而非删除。"
fi

log "== baseline_collect done =="
