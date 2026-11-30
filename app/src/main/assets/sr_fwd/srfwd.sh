#!/system/bin/sh
# srfwd.sh —— 仪表端常驻取数转发（srfwd，Go 编译，32-bit ARM）
#
# 取数三档里最快的一档：
#   srfwd    常驻 godbus 客户端，GetAll 只在启动时一次，之后纯信号驱动
#   srmon    gdbus monitor + awk
#   srstream 每帧 fork gdbus + GetAll 全量（兜底）
#
# 用法：srfwd.sh [PEER_IP] [PORT]        前台阻塞（由调用方 setsid 后台化）
#
# 两个曾经踩过的坑，这里都绕开了：
# 1) 仪表上的 ps 不输出完整 cmdline，按 "$DIR/[s]srfwd" 匹配永远失败，
#    看门狗因此每 30 s 误判"进程已死"并重复拉起。这里改用 /proc/PID/cmdline 扫描。
# 2) 旧看门狗（srwatch.sh）用同一套错误的 ps 判断，会把正常运行的 srfwd 反复重启。
#    本脚本启动时直接把它清掉，自己承担重启职责（下面的 while + wait）。
SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -d "$SELF_DIR" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"

PEER=${1:-172.20.1.45}
PORT=${2:-7000}
if [ -f "$DIR/port" ] && [ "$#" -lt 2 ]; then
  _p=$(cat "$DIR/port" 2>/dev/null)
  [ -n "$_p" ] && PORT=$_p
fi

BIN="$DIR/srfwd"
[ -f "$BIN" ] || { echo "srfwd missing in $DIR" >&2; exit 1; }
chmod 755 "$BIN" 2>/dev/null
mkdir -p "$DIR/log" 2>/dev/null

# 按 /proc/PID/cmdline 的子串匹配杀进程（用于二进制路径）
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

# 只杀"以本脚本为 argv[2] 的 sh 进程"。
# 不能用子串匹配：执行本条命令的父 shell（sh -c "setsid sh /data/sr/srfwd.sh ..."）
# 的命令行里也含脚本路径，会被一起杀掉，导致后续命令根本跑不完。
kill_script_instances() {
  target="$1"
  for d in /proc/[0-9]*; do
    pid=${d#/proc/}
    [ "$pid" = "$$" ] && continue
    [ -r "$d/cmdline" ] || continue
    a=$(tr '\0' '\n' < "$d/cmdline" 2>/dev/null | sed -n '2p')
    [ "$a" = "$target" ] && kill "$pid" 2>/dev/null
  done
}

# 清掉其它 srfwd.sh 实例：部署/手动重启可能留下多个，会各起一个取数进程，
# 两个进程同时往车机推帧 → 数据交错、帧号乱跳。
# 注意不碰 srwatch.sh：它用 /proc 扫描本脚本是否存活，是"sh 挂了"这层的兜底。
kill_script_instances "$DIR/srfwd.sh"
# 清掉残留的取数进程（注意带空格，避免匹配到 srfwd.sh 自己）
kill_matching "$DIR/srfwd "
kill_matching "$DIR/srfwd_new "
sleep 1

echo $$ > "$DIR/srfwd_sh.pid"

while : ; do
  "$BIN" -peer "$PEER:$PORT" -log "$DIR/log/srfwd.log" &
  echo $! > "$DIR/srfwd.pid"
  wait $!
  echo "$(date '+%F %T') srfwd exited, restart in 2s" >> "$DIR/log/srfwd.log"
  sleep 2
done
