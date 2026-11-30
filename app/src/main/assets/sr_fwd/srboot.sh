#!/system/bin/sh
# srboot.sh —— 开机引导：幂等拉起 srstream + 看门狗
# 安装位置：/data/sr/（不放 /data/p7assist/ 里，避免被仪表助手卸载时 rm -rf 连带删掉）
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

# SR 取数脚本与小地图脚本可能分开部署（例如只部署了小地图）。
# 以前这里直接 exit 0，等于"只装小地图"时后面的小地图拉起块永远不执行 —— 小地图因此完全不启动。
SR_READY=0
[ -f "$DIR/srstream.sh" ] && SR_READY=1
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

# D-Bus 会话地址里的随机串每次开机都变，清掉 srframe.sh 的地址缓存，
# 否则会带着上一次开机的地址去连（连不上会每帧失败重试，数据帧率掉到 0）
rm -f "$DIR/.dbus_env" 2>/dev/null

# 权限兜底（FTP 写入的文件常见 644；这里不依赖 x 位，全部用 sh 调用）
chmod 755 "$DIR/srparse.awk" "$DIR/srframe.sh" "$DIR/srstream.sh" \
          "$DIR/srmon.awk" "$DIR/srmon.sh" "$DIR/srfwd" "$DIR/srfwd.sh" \
          "$DIR/srboot.sh" "$DIR/srwatch.sh" \
          "$DIR/srbootinstall.sh" "$DIR/srbootuninstall.sh" 2>/dev/null

log "boot start peer=$PEER_IP:$PEER_PORT mode=$MODE sr_ready=$SR_READY"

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

# 切换模式时把其它几种杀掉，避免多路同时往车机推同一份数据
kill_others() {
  [ "$PROG" = "srstream.sh" ] || kill_matching "$DIR/srstream.sh"
  [ "$PROG" = "srmon.sh" ]   || kill_matching "$DIR/srmon.sh"
  if [ "$PROG" != "srfwd" ]; then
    kill_matching "$DIR/srfwd "
    rm -f "$DIR/srfwd.pid" "$DIR/srfwd_sh.pid" 2>/dev/null
  fi
}
# ---------------- SR 取数进程（仅当 SR 脚本存在时） ----------------
if [ "$SR_READY" = "1" ]; then
    case "$MODE" in
      fwd)    PROG=srfwd ;;
      mon)    PROG=srmon.sh ;;
      *)      PROG=srstream.sh ;;
    esac
    kill_others

    # 幂等：fwd 模式看 pid 文件（ps 匹配不可靠），其余模式仍按路径
    RUNNING=0
    if [ "$MODE" = "fwd" ]; then
      for _f in srfwd_sh.pid srfwd.pid; do
        [ -f "$DIR/$_f" ] || continue
        _fp=$(cat "$DIR/$_f" 2>/dev/null)
        [ -n "$_fp" ] && kill -0 "$_fp" 2>/dev/null && RUNNING=1
      done
    else
      if ps | grep -q "$DIR/[s]$PROG"; then RUNNING=1; fi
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
else
  log "srstream.sh missing in $DIR, SR stream skipped (minimap 仍会按下文拉起)"
fi

# 看门狗：直接拉起，由 srwatch 自己做单实例判断。
# 不要用 ps | grep 预判 —— 仪表上的 ps 不输出完整命令行，永远匹配不到，
# 会一直以为"已经在跑"从而一个都不启动。
# srwatch 同时守护 SR 取数进程与小地图推流（v2.2.15-mmsr），因此与 SR_READY 无关
if [ -f "$DIR/srwatch.sh" ]; then
  setsid sh "$DIR/srwatch.sh" "$PEER_IP" "$PEER_PORT" >> "$DIR/log/srwatch.out" 2>&1 < /dev/null &
  log "srwatch launched pid=$!"
fi

# ---------------- 小地图推流（v2.2.11-mmsr，minimap-sr-link） ----------------
# 与 SR 完全同一条链路：同目录 "/data/sr、同端口 7000、车机同一个 SrReceiverService，
# 只是链路内容换成 "MMF <len>" + JPEG。SR 的 fwd/mon/stream 选择逻辑与 srwatch 不动。
if [ -f "$DIR/mmframe.sh" ] && [ -f "$DIR/mmstream.sh" ]; then
  chmod 755 "$DIR/mmframe.sh" "$DIR/mmstream.sh" 2>/dev/null
  MMPIDF="$DIR/mmstream.pid"
  RUNNING_MM=0
  if [ -f "$MMPIDF" ]; then
    _MP=$(cat "$MMPIDF" 2>/dev/null | tr -d ' \r\n')
    case "$_MP" in ''|*[!0-9]*) _MP="" ;; esac
    if [ -n "$_MP" ] && [ -r "/proc/$_MP/cmdline" ] \
       && tr '\0' ' ' < "/proc/$_MP/cmdline" 2>/dev/null | grep -q "mmstream.sh"; then
      RUNNING_MM=1
    fi
  fi
  # pid 文件不可靠时按 /proc/PID/cmdline 兜底扫一遍（仪表 ps 不输出完整命令行）
  if [ "$RUNNING_MM" = "0" ]; then
    for f in /proc/[0-9]*/cmdline; do
      if tr '\0' ' ' < "$f" 2>/dev/null | grep -q "$DIR/mmstream.sh"; then
        RUNNING_MM=1
        break
      fi
    done
  fi
  if [ "$RUNNING_MM" = "1" ]; then
    log "mmstream already running, skip"
  else
    setsid sh "$DIR/mmstream.sh" "$PEER_IP" "$PEER_PORT" "$PER_CONN" 0 \
      >> "$DIR/log/mmstream.out" 2>&1 < /dev/null &
    echo $! > "$MMPIDF" 2>/dev/null
    log "mmstream started pid=$! peer=$PEER_IP:$PEER_PORT per=$PER_CONN"
  fi
else
  log "mmframe.sh/mmstream.sh missing in $DIR, minimap stream skipped"
fi
