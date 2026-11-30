#!/system/bin/sh
# handler_p2.sh  v2  —  P2 灰度链路接收端落盘器（Toybox 0.8.4 兼容，sh + awk）
#
# 启动（车机侧）：
#   setsid nc -L -p 7001 sh /data/local/tmp/handler_p2.sh >/dev/null 2>&1 &
#
# v2 相对 v1 的四处修改（对应测试端实测反馈）：
#   1. lines_total 统计修正：v1 只累加帧数，实测写 102 行却报 3；现分列 frames / lines_total。
#   2. 半帧判据改为 lines != 34：34 行以下丢弃，35 行以上同样整帧丢弃，
#      避免超长帧把后续帧边界整体推向污染。帧边界只认 T= 起头，丢弃不连锁。
#   3. 并发安全：v1 多个 awk 同写一个文件会交错。已从"共享单文件 + 滚动清空"
#      改为"每连接一个独立段文件"——nc -L 每连接派生独立进程，段文件名唯一，
#      结构性消除竞争，不需要 flock（Toybox sh 下没有可靠 flock）。
#      段文件同时天然记录断连边界：一个 .seg = 一次连接，闪断一目了然。
#   4. 滚动改为按段数保留（SEGKEEP=12，每段约 70KB），不再整文件清空丢数据。
#
# 产物：
#   进行中：/data/local/tmp/sr_live_p2.<yyyymmdd-hhmmss>.<pid>.part   （可 tail -f）
#   已收尾：/data/local/tmp/sr_live_p2.<yyyymmdd-hhmmss>.<pid>.seg
#   统计  ：/data/local/tmp/handler_p2.stats   每连接一行
#
# 对照用法：
#   最近一次连接： cat $(ls -t /data/local/tmp/sr_live_p2.*.seg | head -1)
#   全部连接    ： cat /data/local/tmp/sr_live_p2.*.seg
#   实时观察    ： tail -f /data/local/tmp/sr_live_p2.*.part
#
# 可调环境变量：OUTBASE（默认 /data/local/tmp/sr_live_p2）、SEGKEEP（默认 12）
# 注意：接收端不设 PER_CONN 帧数上限，100 只保留在推送端（避免双上限边界丢帧、
#       且断连判据只留一个来源）。

OUTBASE=${OUTBASE:-/data/local/tmp/sr_live_p2}
SEGKEEP=${SEGKEEP:-12}
STATS=${STATS:-/data/local/tmp/handler_p2.stats}

TS=$(date +%Y%m%d-%H%M%S)
CONN="$OUTBASE.$TS.$$.part"

echo "conn_start $TS $$ $CONN" >> "$STATS"

awk -v out="$CONN" -v sf="$STATS" '
# --- 整帧提交：只认 34 行，帧边界只由 T= 决定，丢弃不连锁 ---
function emit() {
    if (cur == "") return
    if (lines < 34) { short++; cur = ""; lines = 0; return }
    if (lines > 34) { bad++;  cur = ""; lines = 0; return }
    printf "%s\n", cur >> out
    close(out)                       # 每帧 flush，tail -f 立即可见
    frames++; lines_total += lines
    cur = ""; lines = 0
}
BEGIN { cur = ""; lines = 0; frames = 0; lines_total = 0; short = 0; bad = 0 }
/^T=/ {
    emit()                           # 见到新帧头，先结算上一帧
    cur = $0; lines = 1; next
}
{
    if (cur == "") next              # 帧头之前的残行直接丢
    cur = cur "\n" $0; lines++
}
END {
    emit()
    printf "conn_end pid_out=%s frames=%d lines_total=%d short_dropped=%d bad_dropped=%d\n", \
           out, frames, lines_total, short, bad >> sf
    close(sf); close(out)
}
'

# --- 收尾：有内容才归档为 .seg，空连接直接删掉，避免污染对照集 ---
if [ -s "$CONN" ]; then
    mv "$CONN" "${CONN%.part}.seg"
else
    rm -f "$CONN"
    echo "conn_empty $CONN" >> "$STATS"
fi

# --- 按段数保留，丢弃最旧的段（依 mtime 排序，Toybox ls -t 可用） ---
ls -t "$OUTBASE".*.seg 2>/dev/null | tail -n +$((SEGKEEP + 1)) | while read -r f; do
    rm -f "$f"
    echo "seg_evict $f" >> "$STATS"
done
