#!/system/bin/sh
# VER=mgrab-v1.1-b67
############################################################
# mgrab.sh  v1.1  (打包标记 VER=mgrab-v1.1-b67)
# 仪表侧 ECluster 进程堆内 JPEG 采集 + HTTP 单帧服务
#
# 目标平台 : i.MX6 / Android 12 (user, ro.debuggable=1, ro.secure=0)
# 所需权限 : root
# 依赖工具 : busybox 的 sh dd grep tail head cat wc nc date（sort 可选，缺失时自动退化）
#
# 红线     : 本脚本仅手工启动，严禁写入任何开机自启 / 重启拉起链路
#
# 设计要点 :
#   1) 定点直取：启动时在 ECluster 堆内定位一次 JPEG SOI 地址，之后每周期
#      只读该地址起的一个固定窗口，不做全堆扫描、不做帧头帧尾配对校验。
#   2) 失败跳过：定位失败 / 取帧失败一律立即返回，绝不在主循环里等待，
#      因此不会出现"卡住很久不刷新"。
#   3) beta24 出帧层回退修复：系统无独立 nc 时回退 busybox 必须补 nc 子命令；
#      nc 每次失败写 nc.last（NCFAIL rc=... err=...），do_tail 用 ne= 带回。
#   4) 源未变化时重复上一帧：不产生新 JPEG 时不覆盖 cur.jpg，接收端自然
#      拿到上一帧，视觉上不会黑屏或卡死。
#   5) PID 自愈：ECluster 重启后 PID 变化，通过 head 3 字节廉价判据
#      发现失效并重新定位一次。
#
# 用法 :
#   sh mgrab.sh serve     常驻：采集循环 + HTTP 服务（推荐）
#   sh mgrab.sh lo        仅采集循环，不起 HTTP（调试用）
#   sh mgrab.sh once      采一帧落盘后退出（自检用）
#   sh mgrab.sh status    打印当前状态
#   sh mgrab.sh stop      停止
#
# 环境变量（均可选）:
#   PROC=ECluster  PORT=18080  INTERVAL=0.2  MIN_LEN=1024  MAX_LEN=204800
#   WIN_PAGES=64  STAGE1_PAGES=24  BLK=262144  MAX_SCAN=67108864
#   MGRAB_DIR=/data/local/tmp/mgrab
#
# HTTP 接口 :
#   GET http://<仪表IP>:<PORT>/            200 image/jpeg
#   GET http://<仪表IP>:<PORT>/frame.jpg   200 image/jpeg
#                                          503 text/plain（尚未取到任何帧）
############################################################

PROC=${PROC:-ECluster}
PORT=${PORT:-18080}
INTERVAL=${INTERVAL:-0.2}
MIN_LEN=${MIN_LEN:-1024}
MAX_LEN=${MAX_LEN:-204800}
WIN_PAGES=${WIN_PAGES:-64}
STAGE1_PAGES=${STAGE1_PAGES:-24}
BLK=${BLK:-262144}
MAX_SCAN=${MAX_SCAN:-67108864}
MGRAB_VER=mgrab-v1.1-b67

D=${MGRAB_DIR:-/data/local/tmp/mgrab}
STATE=$D/state
CUR=$D/cur.jpg
WIN=$D/win.bin
VTMP=$D/ver.bin
LOG=$D/mgrab.log
PIDF=$D/mgrab.pid

mkdir -p "$D" 2>/dev/null || exit 1

# JPEG 二进制特征
SOI3=$(printf '\377\330\377')
EOI2=$(printf '\377\331')

log() { echo "$(date '+%m-%d %H:%M:%S' 2>/dev/null) $*" >> "$LOG"; }

# ---------- 基础函数 ----------
get_pid() {
  _p=$(pidof "$PROC" 2>/dev/null)
  echo "${_p%% *}"
}

h2d() { echo $((0x$1)); }

# 候选段枚举（v1.1 修正）：原实现用 `$6 == ""` 挑「最大匿名 rw 段」，在 i.MX6
# 这类 glibc 目标上会把真正承载 JPEG 的 [heap] 段整段排除（$6 恰为 "[heap]"），
# 于是每轮都在十几 KB 的空段里空扫。现改为按优先级枚举：
#   1) [heap]（glibc malloc 主堆，C/C++ 程序的小地图帧就在这里）
#   2) [anon:*] / ashmem 命名匿名段
#   3) 其余 rw 段（含已命名的 .data/.bss，作为兜底）
# 排序只在标签层面做，具体大小由调用方按 MAX_SCAN 总预算控制。
heap_cands() {
  awk '$2 ~ /^rw/ {
         split($1, a, "-");
         k = ($6 == "[heap]") ? 1 : ((($6 ~ /^\[anon/) || ($6 ~ /ashmem/)) ? 2 : 3);
         print k" "a[1]" "a[2];
       }' "/proc/$1/maps" 2>/dev/null | {
    # 仪表 busybox 可能不带 sort：无 sort 时退化为 maps 原序（候选集不变，仅优先级不排序）。
    # 全程走管道，不在 $D 落任何临时文件——否则会被清场/残留判定当成旧文件。
    if command -v sort >/dev/null 2>&1; then
      sort -n -k1,1 2>/dev/null | awk '{print $2"/"$3}'
    else
      awk '{print $2"/"$3}'
    fi
  }
}

# 校验候选地址是否为一帧结构完整的 JPEG：以 SOI 起、在窗口内能读到 EOI、长度合规。
verify_jpeg() {
  _vp=$1; _va=$2
  _vsk=$((_va / 4096))
  _vrel=$((_va - _vsk * 4096))
  dd if="/proc/$_vp/mem" bs=4096 skip=$_vsk count=$WIN_PAGES of="$VTMP" 2>>"$LOG" || return 1
  _vsz=$(wc -c < "$VTMP" 2>/dev/null)
  [ -z "$_vsz" ] && return 1
  [ "$_vsz" -le "$_vrel" ] && return 1
  _veoi=$(tail -c +$((_vrel + 1)) "$VTMP" 2>/dev/null \
          | grep -abo -m1 "$EOI2" 2>/dev/null | head -n1 | cut -d: -f1)
  [ -z "$_veoi" ] && return 1
  _vlen=$((_veoi + 2))
  [ "$_vlen" -lt "$MIN_LEN" ] && return 1
  [ "$_vlen" -gt "$MAX_LEN" ] && return 1
  return 0
}

# 在候选段内定位 SOI 绝对地址（仅启动/失效时调用）。
# 同一次扫描内遇到多个 SOI 会逐个做 JPGE 结构校验，避免落在已释放的旧帧头上。
locate_soi() {
  _pid=$1
  _scanned=0
  _segs=0
  for _seg in $(heap_cands "$_pid"); do
    _lo=$(h2d "${_seg%%/*}") 2>/dev/null || continue
    _hi=$(h2d "${_seg##*/}") 2>/dev/null || continue
    [ "$_hi" -le "$_lo" ] && continue
    [ $(( _hi - _lo )) -lt 8192 ] && continue
    _segs=$((_segs + 1))
    _cur=$_lo
    while [ "$_cur" -lt "$_hi" ]; do
      _win=$(( _cur + BLK ))
      [ "$_win" -gt "$_hi" ] && _win=$_hi
      _sk=$(( _cur / 4096 ))
      _cnt=$(( (_win - _cur + 4095) / 4096 ))
      _offs=$(dd if="/proc/$_pid/mem" bs=4096 skip=$_sk count=$_cnt 2>>"$LOG" \
              | grep -abo "$SOI3" 2>/dev/null | cut -d: -f1 | head -n 12)
      for _o in $_offs; do
        _cand=$(( _sk * 4096 + _o ))
        if verify_jpeg "$_pid" "$_cand"; then
          log "locate ok addr=$_cand scanned=$_scanned segs=$_segs"
          echo "$_cand"
          return 0
        fi
      done
      _scanned=$((_scanned + (_win - _cur)))
      if [ "$_scanned" -ge "$MAX_SCAN" ]; then
        log "locate budget hit scanned=$_scanned segs=$_segs"
        return 1
      fi
      _cur=$_win
    done
  done
  log "locate exhausted scanned=$_scanned segs=$_segs"
  return 1
}

# 采一帧；成功返回 0 且已原子更新 cur.jpg
grab() {
  _pid=$(get_pid)
  [ -z "$_pid" ] && { log "pid not found ($PROC)"; return 1; }

  _addr=""
  if [ -f "$STATE" ]; then
    read _sp _sa < "$STATE" 2>/dev/null
    [ "$_sp" = "$_pid" ] && [ -n "$_sa" ] && _addr=$_sa
  fi

  # 廉价判据：只读 3 字节确认基址仍指向 SOI
  if [ -n "$_addr" ]; then
    if ! dd if="/proc/$_pid/mem" bs=1 skip=$_addr count=3 2>/dev/null \
         | grep -aq "$SOI3" 2>/dev/null; then
      log "head invalid, will relocate"
      _addr=""
    fi
  fi

  if [ -z "$_addr" ]; then
    _addr=$(locate_soi "$_pid")
    [ -z "$_addr" ] && { log "locate failed pid=$_pid (see previous locate line)"; return 1; }
    echo "$_pid $_addr" > "$STATE"
    log "relocated pid=$_pid addr=$_addr"
  fi

  _sk=$((_addr / 4096))
  _rel=$((_addr - _sk * 4096))
  _flen=""

  # 两阶段读窗口：先 96KB，不够再读 256KB
  for _pg in $STAGE1_PAGES $WIN_PAGES; do
    [ "$_pg" -lt "$STAGE1_PAGES" ] && _pg=$STAGE1_PAGES
    dd if="/proc/$_pid/mem" bs=4096 skip=$_sk count=$_pg of="$WIN" 2>/dev/null || return 1
    _sz=$(wc -c < "$WIN" 2>/dev/null)
    [ -z "$_sz" ] && return 1
    [ "$_sz" -le "$_rel" ] && return 1
    _eoi=$(tail -c +$((_rel + 1)) "$WIN" 2>/dev/null \
           | grep -abo -m1 "$EOI2" 2>/dev/null | head -n1 | cut -d: -f1)
    if [ -n "$_eoi" ]; then
      _flen=$((_eoi + 2))
      break
    fi
  done

  [ -z "$_flen" ] && { log "eoi not found pid=$_pid addr=$_addr"; return 1; }
  [ "$_flen" -lt "$MIN_LEN" ] && { log "frame too short $_flen"; return 1; }
  [ "$_flen" -gt "$MAX_LEN" ] && { log "frame too long $_flen"; return 1; }

  tail -c +$((_rel + 1)) "$WIN" 2>/dev/null | head -c $_flen > "$CUR.tmp" 2>/dev/null || return 1
  _got=$(wc -c < "$CUR.tmp" 2>/dev/null)
  [ "$_got" = "$_flen" ] || { rm -f "$CUR.tmp" 2>/dev/null; return 1; }
  mv -f "$CUR.tmp" "$CUR" 2>/dev/null || return 1
  return 0
}

# ---------- HTTP 单帧服务 ----------
# 这一层是整条链路里唯一没有被「测试端在仪表上跑通」覆盖过的环节：
# 他验证的是 grab 能不能从堆里抠出一帧落到 cur.jpg，而车机走的是 cur.jpg → nc 出帧。
# 出帧靠 nc 的 -l/-p/-w 语义，这在精简 Android 环境里并不统一，且此处原先把
# nc 的 stderr 连同 stdout 一起丢进 /dev/null，于是「端口没听」和「nc 不认参数」
# 在日志里长得一模一样，现场无法区分，只能猜。
# 现在探测一次 nc，并把失败回包只记首次与每 50 次，避免刷屏。
#
# beta24 critical fix：
#   1) 回退到 busybox 时，必须补「nc」子命令：busybox 是 applet 复用二进制，
#      `busybox -l -p PORT` 会被当成非法 applet 直接退出，正确写法是
#      `busybox nc -l -p PORT`。旧代码只把 NCBIN 指到 busybox 却没补子命令，
#      系统没有独立 nc 的仪表上 18080 根本没人监听 → 出帧层从未跑通。
#   2) 监听退出码非 0 时，必须在 mgrab.log 留下带 `NCFAIL` 前缀的行：
#      do_tail 取日志末行，采集循环的 eoi/pid 日志会把它冲掉，带前缀 + 独立
#      nc.last 文件后，自检能直接读到出帧层的真实失败原因。
NC_IS_BB=0
NCBIN=$(command -v nc 2>/dev/null)
if [ -z "$NCBIN" ] && [ -x /data/local/tmp/busybox ]; then
  NCBIN=/data/local/tmp/busybox
  NC_IS_BB=1
fi

nc_serve() {
  [ -z "$NCBIN" ] && { echo "NONC" > "$D/nc.last"; return 0; }
  if [ "$NC_IS_BB" = "1" ]; then
    "$NCBIN" nc -l -p "$PORT" -w 3 >/dev/null 2>"$D/nc.err"
  else
    "$NCBIN" -l -p "$PORT" -w 3 >/dev/null 2>"$D/nc.err"
  fi
  _rc=$?
  [ "$_rc" = "0" ] && { echo "OK" > "$D/nc.last"; return 0; }
  _k=$(cat "$D/nc.n" 2>/dev/null)
  [ -n "$_k" ] || _k=0
  _k=$((_k + 1))
  echo "$_k" > "$D/nc.n" 2>/dev/null
  _e=$(head -n 1 "$D/nc.err" 2>/dev/null | tr -d '\r' | tr -c 'a-zA-Z0-9:=._-' ' ' | cut -c1-48)
  [ -n "$_e" ] || _e=none
  echo "NCFAIL rc=$_rc n=$_k err=$_e" > "$D/nc.last" 2>/dev/null
  if [ "$_k" = "1" ] || [ $((_k % 50)) = 0 ]; then
    log "NCFAIL rc=$_rc n=$_k err=$_e"
  fi
  return 0
}

serve() {
  if [ -z "$NCBIN" ]; then
    log "abort: nc not found, cannot listen on :$PORT"
    return 1
  fi
  log "http listen on :$PORT nc=$NCBIN"
  while :; do
    if [ -s "$CUR" ]; then
      _n=$(wc -c < "$CUR" 2>/dev/null)
      [ -z "$_n" ] && _n=0
      if [ "$_n" -gt 0 ]; then
        {
          printf 'HTTP/1.1 200 OK\r\n'
          printf 'Content-Type: image/jpeg\r\n'
          printf 'Content-Length: %d\r\n' "$_n"
          printf 'Cache-Control: no-store, no-cache, must-revalidate\r\n'
          printf 'Pragma: no-cache\r\n'
          printf 'Connection: close\r\n\r\n'
          cat "$CUR"
        } | nc_serve
        continue
      fi
    fi
    {
      printf 'HTTP/1.1 503 Service Unavailable\r\n'
      printf 'Content-Type: text/plain\r\n'
      printf 'Content-Length: 8\r\n'
      printf 'Connection: close\r\n\r\n'
      printf 'no frame'
    } | nc_serve
  done
}

# ---------- 采集循环 ----------
SLEEPV=$INTERVAL
if ! sleep 0.1 2>/dev/null; then
  SLEEPV=1
  log "float sleep unsupported, fallback interval=1s"
fi

loop() {
  while :; do
    grab
    sleep "$SLEEPV" 2>/dev/null
  done
}

# ---------- 入口 ----------
case "$1" in
  serve)
    echo $$ > "$PIDF"
    echo "$MGRAB_VER" > "$D/ver"
    loop &
    _lp=$!
    trap 'kill $_lp 2>/dev/null; exit 0' INT TERM
    serve
    ;;
  lo)
    echo $$ > "$PIDF"
    echo "$MGRAB_VER" > "$D/ver"
    loop
    ;;
  once)
    if grab; then
      echo "OK $(wc -c < "$CUR") bytes -> $CUR"
    else
      echo "FAIL, see $LOG"
      exit 1
    fi
    ;;
  status)
    echo "proc   : $PROC (pid $(get_pid))"
    echo "state  : $(cat "$STATE" 2>/dev/null)"
    echo "frame  : $(wc -c < "$CUR" 2>/dev/null) bytes  $CUR"
    echo "logs   :"
    tail -n 12 "$LOG" 2>/dev/null
    ;;
  stop)
    [ -f "$PIDF" ] && kill "$(cat "$PIDF")" 2>/dev/null
    pkill -f "mgrab.sh" 2>/dev/null
    echo "stopped"
    ;;
  *)
    echo "usage: sh mgrab.sh {serve|lo|once|status|stop}"
    ;;
esac
