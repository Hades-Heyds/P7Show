#!/bin/sh
# srstop.sh —— 一键停止 + 清理仪表端（给 30510 用短命令调用：sh /data/sr/srstop.sh）
#
# 为什么单独做成脚本：30510 管理通道对单条命令长度有限制，把
# 「扫 /proc 杀进程 + 删一堆文件 + 复查」这种长命令直接发过去会被截断或拒绝。
# 脚本本体部署时随其它文件一起投送，调用侧只发一条 25 字符的命令。

DIR=/data/sr

# 30510 有时只回「合法帧头 + 空 stdout」（实测 len=20），App 拿不到命令输出。
# 所以脚本把复查结论另写一份到 /data 根下（FTP chroot 可见），由 App 走 FTP 读回。
# 放在 /data 而不是 $DIR：$DIR 结尾会被 rmdir 删掉，结果文件必须留在能读到的位置。
RESULT=/data/.sr_restore_result
# 先抹掉上次可能残留的旧结果，避免 App 轮询时读到过期结论。
rm -f "$RESULT" 2>/dev/null

# 0) 旧版本可能在 rc.local / p7boot.sh 里写过自启行：先就地清一遍再杀进程，
#    否则看门狗类型的自启会把它拉回来。没有该脚本就跳过（新版部署不再写自启）。
if [ -f "$DIR/srbootuninstall.sh" ]; then
    sh "$DIR/srbootuninstall.sh" >/dev/null 2>&1
fi

# 1) 停进程：扫 /proc/*/cmdline（仪表 ps 不输出完整命令行，按路径 grep 永远匹配不到）
for d in /proc/[0-9]*; do
    p=${d#/proc/}
    [ "$p" = "$$" ] && continue
    [ -r "$d/cmdline" ] || continue
    a=$(tr '\0' '\n' < "$d/cmdline" 2>/dev/null | sed -n '2p')
    case "$a" in
        "$DIR/srstream.sh"|"$DIR/srmon.sh"|"$DIR/srfwd.sh"|"$DIR/srwatch.sh"|"$DIR/srframe.sh")
            kill -9 "$p" 2>/dev/null ;;
    esac
    c=$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null)
    case "$c" in
        "$DIR/srfwd "*) kill -9 "$p" 2>/dev/null ;;
        *"$DIR/srparse.awk"*|*"$DIR/srmon.awk"*) kill -9 "$p" 2>/dev/null ;;
    esac
done
sleep 1

# 2) 删文件（逐文件删，不用 rm -rf 目录，避免误伤 /data/sr 里别的程序文件）
rm -f "$DIR/.wtest" "$DIR/port" "$DIR/srmon.on" "$DIR/.g."* \
      "$DIR/.dbus_env" "$DIR/srfwd.pid" "$DIR/srfwd_sh.pid" "$DIR/srwatch.pid" \
      "$DIR/mode" "$DIR/srmode" 2>/dev/null
for f in srparse.awk srframe.sh srstream.sh srboot.sh srwatch.sh \
         srbootinstall.sh srbootuninstall.sh srmon.awk srmon.sh \
         srfwd srfwd.sh srstop.sh srkill.sh; do
    rm -f "$DIR/$f" 2>/dev/null
done
rm -rf "$DIR/log" 2>/dev/null
rmdir "$DIR" 2>/dev/null

# 3) 复查并输出固定标记（App 侧解析）
if [ -f "$DIR/srstream.sh" ]; then tag=SR_STILL; else tag=SR_GONE; fi

n=0
for d in /proc/[0-9]*; do
    p=${d#/proc/}
    [ "$p" = "$$" ] && continue
    [ -r "$d/cmdline" ] || continue
    a=$(tr '\0' '\n' < "$d/cmdline" 2>/dev/null | sed -n '2p')
    case "$a" in
        "$DIR/srstream.sh"|"$DIR/srmon.sh"|"$DIR/srfwd.sh"|"$DIR/srwatch.sh"|"$DIR/srframe.sh") n=$((n + 1)) ;;
    esac
    c=$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null)
    case "$c" in
        "$DIR/srfwd "*) n=$((n + 1)) ;;
        *"$DIR/srparse.awk"*|*"$DIR/srmon.awk"*) n=$((n + 1)) ;;
    esac
done

# stdout 照旧给 30510（回显正常时 App 直接用）；同时落一份带结束标记的结果文件，
# SRSTOP_DONE 让 App 能确认这份文件已经写完整，不会读到写了一半的内容。
echo "$tag"
echo "SRPROC_$n"
{
    echo "$tag"
    echo "SRPROC_$n"
    echo "SRSTOP_DONE"
} > "$RESULT" 2>/dev/null
