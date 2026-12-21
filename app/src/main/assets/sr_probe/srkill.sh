#!/bin/sh
# srkill.sh —— 只停仪表上的取数进程，**不删文件**
#
# 为什么单独做一个：部署时"停旧进程"原来发的是内联的 for/proc 循环（约 350 字符），
# 30510 管理通道对单条命令长度有限制，长命令会被截断或直接不执行。
# 这里把循环写进脚本，调用侧只发 `sh /data/sr/srkill.sh`（25 字符）。
#
# 与 srstop.sh 的区别：srstop.sh 会删 /data/sr 下的文件和目录（还原用），
# 部署时不能用它 —— 目录被删掉后续 STOR 会失败。本脚本只杀进程。
#
# v2.3.0beta10：补齐管道子进程。srstream.sh / srmon.sh 是 `gdbus | awk | nc` 管道，
# 旧实现只 kill -9 父 shell，awk/srframe 子进程会变成孤儿继续往车机推帧（旧流与新流
# 同时到达 → 帧交错/帧号乱跳）。这里把 srframe.sh、srparse.awk、srmon.awk 一并清掉，
# 写端全部退出后 nc 读到 EOF 自然结束。

DIR=/data/sr

# 扫 /proc/*/cmdline：仪表 ps 不输出完整命令行，按路径 grep 永远匹配不到，
# 必须读 cmdline 的第二段（脚本解释器的参数）和整串（ELF 的 argv[0]）。
for d in /proc/[0-9]*; do
    p=${d#/proc/}
    [ "$p" = "$$" ] && continue
    [ -r "$d/cmdline" ] || continue
    a=$(tr '\0' '\n' < "$d/cmdline" 2>/dev/null | sed -n '2p')
    case "$a" in
        "$DIR/srstream.sh"|"$DIR/srmon.sh"|"$DIR/srfwd.sh"|"$DIR/srwatch.sh"|"$DIR/srkill.sh"|"$DIR/srframe.sh")
            kill -9 "$p" 2>/dev/null ;;
    esac
    c=$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null)
    case "$c" in
        "$DIR/srfwd "*) kill -9 "$p" 2>/dev/null ;;
        *"$DIR/srparse.awk"*|*"$DIR/srmon.awk"*) kill -9 "$p" 2>/dev/null ;;
    esac
done

sleep 1

# 复查残留，输出固定标记供 App 解析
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
echo "SRKILL_$n"
