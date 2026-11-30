#!/system/bin/sh
# srframe.sh —— 取一帧 SR 精简数据到 stdout（24 行 key=value）
#
# 相对早期版本的性能改动（提高数据帧率的关键）：
#   1. D-Bus 地址缓存到 $DIR/.dbus_env，不再每帧遍历 /proc/[0-9]*/environ
#      —— 那一步要读几十个进程的 environ，是最慢的一段；缓存后每帧只 stat 一个文件。
#      地址里的随机串每次开机变，所以 srboot.sh / srbootinstall.sh 在启动时删掉缓存。
#   2. 不再每帧 mkdir -p
#   3. gdbus 输出直接管道进 awk，不落临时文件（省一次写+读+rm）
#
# 定位顺序：脚本自身目录 → /data/sr

SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -f "$SELF_DIR/srparse.awk" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
[ -d "$DIR/log" ] || mkdir -p "$DIR/log" 2>/dev/null

# ---- D-Bus 会话地址：缓存优先 ----
CACHE="$DIR/.dbus_env"
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ] && [ -f "$CACHE" ]; then
  . "$CACHE" 2>/dev/null
fi
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ] && [ -f /tmp/dbus_env ]; then
  . /tmp/dbus_env 2>/dev/null
fi
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ]; then
  for p in /tmp/dbus-*; do
    if [ -S "$p" ]; then
      DBUS_SESSION_BUS_ADDRESS="unix:path=$p"
      break
    fi
  done
fi
# 最后手段：扫进程 environ（慢，只在缓存与 /tmp 都没有时走一次）
if [ -z "$DBUS_SESSION_BUS_ADDRESS" ]; then
  for f in /proc/[0-9]*/environ; do
    v=$(tr '\0' '\n' < "$f" 2>/dev/null | grep -m1 '^DBUS_SESSION_BUS_ADDRESS=')
    if [ -n "$v" ]; then
      export "$v"
      break
    fi
  done
fi
if [ -n "$DBUS_SESSION_BUS_ADDRESS" ]; then
  printf 'DBUS_SESSION_BUS_ADDRESS=%s\nexport DBUS_SESSION_BUS_ADDRESS\n' \
    "$DBUS_SESSION_BUS_ADDRESS" > "$CACHE" 2>/dev/null
fi

if ! command -v gdbus >/dev/null 2>&1; then
  echo "FAIL $(date '+%F %T') gdbus-missing" >> "$DIR/log/srframe.err"
  exit 1
fi

# 取一帧到 stdout。调用时不再 fork 额外的 sh。
frame() {
  gdbus call --session \
    --dest com.xiaopeng.DomainController.Cluster \
    --object-path /com/xiaopeng/DomainController/Cluster \
    --method org.freedesktop.DBus.Properties.GetAll \
    com.xiaopeng.DomainController.Cluster 2>>"$DIR/log/srframe.err" \
    | awk -f "$DIR/srparse.awk"
}

# --loop N：在一个进程里连取 N 帧（srstream.sh 用这个，省掉每帧一层 sh fork）
# --loop 0：无限连取，给长连接用（不再周期性断连，消除每 100 帧的 1 s 空窗）
if [ "$1" = "--loop" ]; then
  LIM=$2
  [ -n "$LIM" ] || LIM=1
  if [ "$LIM" = "0" ]; then
    while : ; do frame; done
  fi
  i=0
  while [ "$i" -lt "$LIM" ]; do
    frame
    i=$((i + 1))
  done
  exit 0
fi

frame
