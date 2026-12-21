#!/bin/sh
# srboot.sh —— 取数引导：按模式幂等拉起取数进程（fwd / mon / stream）+ 看门狗
#
# P7Show 口径（v2.2.31-sr-port，用户决策 R4）：
#   本脚本是仪表侧唯一的 SR 拉起入口，由 App 端经 30510 执行
#   "sh /data/sr/srboot.sh &" 触发；不写 /etc/rc.local、不写 p7boot.sh、
#   不调用 srbootinstall.sh，即仪表开机不做任何 SR 自启。
#   部署只落 12 件，srbootinstall.sh 不再投送（历史遗留仍由 p7setup.sh 清理口径覆盖）。
# 安装位置：/data/sr/（不放 /data/p7assist/ 里，避免被仪表助手卸载时 rm -rf 连带删掉）
#
# 先脱离启动脚本的会话。本脚本在等 D-Bus 就绪时可能停留 60~80 秒，
# 若 p7boot.sh 挂在一个有控制终端的会话里退出，同会话的子进程可能收到 SIGHUP
# 而被打断——那样自启就静默失效了。setsid 之后与 p7boot 完全解耦。
# 仪表上 setsid 由 busybox 提供；没有就照常在前台父进程里跑（不影响启动，只是这一层不加固）。
#
# v2.3.0beta10：30510 侧改发 `sh /data/sr/srboot.sh [mode] &`（23~30 字节，满足 ≤40B 硬约束），
# 入口自己把输出重定向到 /dev/null 并 setsid 脱会话 —— 不再依赖命令行里拼 ">/dev/null 2>&1 &"
# （旧写法叠上 SR_MODE=xxx 前缀会撑到 52~55 字节，超出 30510 短命令上限被截断/不执行）。
# p7setup.sh 调用时带 SR_DETACHED=1 setsid 并自行重定向到 srboot.out，这里跳过避免吞日志。
if [ -z "$SR_DETACHED" ]; then
  if command -v setsid >/dev/null 2>&1; then
    SR_DETACHED=1 exec setsid sh "$0" "$@" >/dev/null 2>&1 </dev/null
  else
    exec >/dev/null 2>&1 </dev/null
  fi
fi

SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -d "$SELF_DIR" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
PEER_IP=${SR_PEER_IP:-172.20.1.45}
PEER_PORT=${SR_PEER_PORT:-7000}
# 车机的实际监听端口由部署时写入 $DIR/port（7000 被同类程序占用时会退到 7001/7002）
if [ -f "$DIR/port" ]; then
  _p=$(cat "$DIR/port" 2>/dev/null)
  [ -n "$_p" ] && PEER_PORT=$_p
fi
PER_CONN=${SR_PER_CONN:-0}     # 0 = 长连接不断，消除每 100 帧的 1 s 空窗

[ -f "$DIR/srstream.sh" ] || exit 0
mkdir -p "$DIR/log" 2>/dev/null
log() { echo "$(date '+%F %T') $*" >> "$DIR/log/boot.log"; }

# 取数模式，优先级从快到慢：
#   fwd    srfwd（Go 常驻 godbus，纯信号驱动，20 fps 量级）
#   mon    srmon（gdbus monitor + awk，8~10 fps，纯脚本无需二进制）
#   stream srstream（每帧 GetAll 全量，2.5 fps，兜底）
# srfwd 优先于 srmon.on：二进制在就用二进制，失败会自动回落。
MODE=stream
if [ -f "$DIR/srmon.on" ] && [ -f "$DIR/srmon.sh" ]; then MODE=mon; fi
if [ -f "$DIR/srfwd" ]; then MODE=fwd; fi

# v2.2.31-sr-port：允许 App 侧显式指定模式（部署页「取数模式」控件），
# 但必须落件齐备才认，否则回落到上面的自动判定，避免指定了一个不存在的模式。
# v2.3.0beta10：来源优先级 SR_MODE 环境变量（旧口径）> 位置参数 $1（App 现行短命令）> $DIR/srmode 文件。
MODE_REQ="${SR_MODE:-$1}"
[ -n "$MODE_REQ" ] || MODE_REQ=$(cat "$DIR/srmode" 2>/dev/null)
case "$MODE_REQ" in
  fwd)
    [ -f "$DIR/srfwd" ] && MODE=fwd ;;
  mon)
    [ -f "$DIR/srmon.sh" ] && MODE=mon ;;
  stream)
    MODE=stream ;;
esac
# 判定结果落盘：p7setup.sh u/d 与 App 状态页都读这一份，
# 保证「界面显示的模式」与「真正在跑的模式」同源（只靠文件存在性推测会漂移）。
echo "$MODE" > "$DIR/mode" 2>/dev/null

# D-Bus 会话地址里的随机串每次开机都变，清掉 srframe.sh 的地址缓存，
# 否则会带着上一次开机的地址去连（连不上会每帧失败重试，数据帧率掉到 0）
rm -f "$DIR/.dbus_env" 2>/dev/null

# 权限兜底（FTP 写入的文件常见 644；这里不依赖 x 位，全部用 sh 调用）
chmod 755 "$DIR/srparse.awk" "$DIR/srframe.sh" "$DIR/srstream.sh" \
          "$DIR/srmon.awk" "$DIR/srmon.sh" "$DIR/srfwd" "$DIR/srfwd.sh" \
          "$DIR/srboot.sh" "$DIR/srwatch.sh" "$DIR/srstop.sh" "$DIR/srkill.sh" \
          "$DIR/srbootuninstall.sh" 2>/dev/null

log "boot start peer=$PEER_IP:$PEER_PORT mode=$MODE"

# 按 /proc/PID/cmdline 找进程并杀掉。
# 仪表上的 ps 不输出完整命令行，按 "$DIR/[s]xxx" 匹配永远失败（曾被误判"进程已死"
# 而反复重复拉起），所以这里直接扫 /proc。
kill_matching() {
  pat="$1"
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    [ -r "$d/cmdline" ] || continue
    c=$(tr '\0' ' ' < "$d/cmdline" 2>/dev/null)
    case "$c" in
      *"$pat"*) kill "$pid" 2>/dev/null ;;
    esac
  done
}

# 按 /proc/PID/cmdline 判活：argv[1] 恰为指定脚本路径。
# 仪表上的 ps 不输出完整 cmdline，`ps | grep "$DIR/[s]xxx"` 恒为假（旧实现在 mon/stream
# 模式下因此每次都被判"没在跑"，重复拉起取数进程；看门狗也每 30s 误重启）。
proc_alive() {
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    [ -r "$d/cmdline" ] || continue
    a=$(tr '\0' '\n' < "$d/cmdline" 2>/dev/null | sed -n '2p')
    [ "$a" = "$1" ] && return 0
  done
  return 1
}

# 切换模式时把其它几种杀掉，避免多路同时往车机推同一份数据。
# v2.3.0beta10：srstream/srmon 是管道（gdbus | awk | nc），kill -9 父 shell 不会带走
# awk/srframe 子进程 —— 旧管道会继续往车机推帧（与新实例重复交错）。这里连管道成员一起清掉。
kill_others() {
  if [ "$PROG" != "srstream.sh" ]; then
    kill_matching "$DIR/srstream.sh"
    kill_matching "$DIR/srframe.sh"
    kill_matching "$DIR/srparse.awk"
  fi
  if [ "$PROG" != "srmon.sh" ]; then
    kill_matching "$DIR/srmon.sh"
    kill_matching "$DIR/srmon.awk"
  fi
  if [ "$PROG" != "srfwd" ]; then
    kill_matching "$DIR/srfwd "
    rm -f "$DIR/srfwd.pid" "$DIR/srfwd_sh.pid" 2>/dev/null
  fi
}
case "$MODE" in
  fwd)    PROG=srfwd ;;
  mon)    PROG=srmon.sh ;;
  *)      PROG=srstream.sh ;;
esac
kill_others

# 幂等：fwd 模式看 pid 文件（并核对 cmdline 含 srfwd，防 pid 复用误判），其余模式按 /proc 判活
RUNNING=0
if [ "$MODE" = "fwd" ]; then
  for _f in srfwd_sh.pid srfwd.pid; do
    [ -f "$DIR/$_f" ] || continue
    _fp=$(cat "$DIR/$_f" 2>/dev/null)
    case "$_fp" in ''|*[!0-9]*) continue ;; esac
    if kill -0 "$_fp" 2>/dev/null; then
      _fc=$(tr '\0' ' ' < "/proc/$_fp/cmdline" 2>/dev/null)
      case "$_fc" in *srfwd*) RUNNING=1 ;; esac
    fi
  done
else
  if proc_alive "$DIR/$PROG"; then RUNNING=1; fi
fi

if [ "$RUNNING" = "1" ]; then
  log "$MODE already running, skip"
else
  i=0
  while [ $i -lt 120 ]; do
    [ -f /tmp/dbus_env ] && break
    sleep 0.5
    i=$((i + 1))
  done
  [ -f /tmp/dbus_env ] || log "dbus_env not ready after 60s, try anyway"

  case "$MODE" in
  fwd)
    rm -f "$DIR/log/srfwd.log"
    SRFWD_CHILD=1 setsid sh "$DIR/srfwd.sh" "$PEER_IP" "$PEER_PORT" \
      >> "$DIR/log/srfwd.out" 2>&1 < /dev/null &
    log "srfwd started"
    # 健康检查：20 s 内必须连上车机，否则杀掉回落轮询模式
    ok=0
    i=0
    while [ $i -lt 40 ]; do
      sleep 0.5
      if grep -q "connected peer=" "$DIR/log/srfwd.log" 2>/dev/null; then ok=1; break; fi
      i=$((i + 1))
    done
    if [ "$ok" != "1" ]; then
      log "srfwd not connected in 20s, fallback to srstream"
      kill_matching "$DIR/srfwd "
      rm -f "$DIR/srfwd.pid" "$DIR/srfwd_sh.pid" 2>/dev/null
      # v2.3.0beta10：回落 stream 后必须同步更新 mode 文件，否则随后拉起的 srwatch
      # 仍按 fwd 盯 srfwd，30s 后把 srfwd.sh 重新拉起来 → 与 srstream 双路推帧交错。
      echo "stream" > "$DIR/mode" 2>/dev/null
      setsid sh "$DIR/srstream.sh" "$PEER_IP" "$PEER_PORT" "$PER_CONN" 0 \
        >> "$DIR/log/srstream.out" 2>&1 < /dev/null &
      log "srstream fallback started"
    fi
    ;;
  mon)
    SRMON_CHILD=1 setsid sh "$DIR/srmon.sh" "$PEER_IP" "$PEER_PORT" \
      >> "$DIR/log/srmon.out" 2>&1 < /dev/null &
    log "srmon started"
    ;;
  *)
    setsid sh "$DIR/srstream.sh" "$PEER_IP" "$PEER_PORT" "$PER_CONN" 0 \
      >> "$DIR/log/srstream.out" 2>&1 < /dev/null &
    log "srstream started"
    ;;
  esac
fi

# 看门狗：直接拉起，由 srwatch 自己做单实例判断。
# 不要用 ps | grep 预判 —— 仪表上的 ps 不输出完整命令行，永远匹配不到，
# 会一直以为"已经在跑"从而一个都不启动。
if [ -f "$DIR/srwatch.sh" ]; then
  setsid sh "$DIR/srwatch.sh" "$PEER_IP" "$PEER_PORT" >> "$DIR/log/srwatch.out" 2>&1 < /dev/null &
  log "srwatch launched pid=$!"
fi
