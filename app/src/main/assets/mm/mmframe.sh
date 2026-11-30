#!/system/bin/sh
# mmframe.sh —— 取一帧小地图 JPEG 到 stdout（"MMF <len>\n" + len 字节原始 JPEG）
#
# 与 srframe.sh 完全同构：
#   1. 定位脚本自身目录；依赖文件缺失时回退 /data/sr（与 SR 同目录）
#   2. 日志一律落 $DIR/log/mmframe.err，stdout 只准出帧数据（nc 直推，不能掺日志）
#   3. 支持 --loop N（连取 N 帧）与 --loop 0（无限连取，给 PER=0 长连接用）
#   4. 取帧失败时重发上一帧保活（与 mmgrab.sh 一致），绝不空转断流
#
# 取帧算法原样沿用 mmgrab.sh（已在仪表上验证）：
#   快路径  地址+长度缓存 → 页对齐小窗直读
#   慢路径  整堆 256 KB 块扫描找最近的严格头
#   判据    严格头 ff d8 ff e0 00 10 4a 46 + 尾部 ff d9 + 长度 5 KB ~ 200 KB
#
# 输出协议（车机 SrReceiverService 解析，与 SR 文本行同一条连接）：
#   MMF <len>\n 紧跟 len 字节原始 JPEG
SELF_DIR=$(cd "$(dirname "$0")" && pwd 2>/dev/null)
[ -n "$SELF_DIR" ] || SELF_DIR=$(dirname "$0")
[ -d "$SELF_DIR" ] || SELF_DIR=/data/sr
DIR="$SELF_DIR"
[ -d "$DIR/log" ] || mkdir -p "$DIR/log" 2>/dev/null

# ---------------- 以下为 mmgrab.sh 的取帧算法（原样搬入，只把状态目录改成独立一份） ----------------
PROC=${PROC:-ECluster}
INTERVAL=${INTERVAL:-1}
MIN_LEN=${MIN_LEN:-5120}
MAX_LEN=${MAX_LEN:-204800}
SCAN_BLOCK=${SCAN_BLOCK:-262144}
WINDOW=${WINDOW:-212992}
MAX_CAND=${MAX_CAND:-4}
ONESHOT=${ONESHOT:-0}

# 状态与临时文件一律放 /tmp（内存盘），不碰 /data 写入寿命
ST=${MMF_STATE:-/tmp/mmf_state}   # 与旧 mmgrab 的状态目录分开，避免新老进程互踩缓存
mkdir -p "$ST" 2>/dev/null
PIDF="$ST/pid"
ADDRF="$ST/addr"          # "<SOI 绝对地址> <帧长>"
WIN="$ST/win.bin"
HEXF="$ST/win.hex"
SOIF="$ST/soi.txt"
EOIF="$ST/eoi.txt"
PICKF="$ST/pick.txt"
FRAMEF="$ST/frame.jpg"
LASTF="$ST/last.jpg"
FAILN="$ST/failn"
DIAG=""

PID=""
START=0
END=0

log() { echo "$(date '+%F %T') $*" >> "$DIR/log/mmframe.err" 2>/dev/null; }  # 诊断只进日志，不进 stdout

for _t in dd grep awk head tail cut tr wc; do
  command -v "$_t" >/dev/null 2>&1 || { log "FATAL TOOLS missing=$_t"; exit 1; }
done

# hexdump 改为可选依赖：仪表精简 rootfs 常常没有 hexdump，
# 缺它就直接 exit 1 会让整条小地图链路无声瘫掉。这里退化为 od 兜底，
# 两者都没有才真正判失败（并明确写进日志）。
HEXTOOL=""
if command -v hexdump >/dev/null 2>&1; then
  HEXTOOL=hexdump
elif command -v od >/dev/null 2>&1; then
  HEXTOOL=od
else
  log "FATAL TOOLS missing=hexdump|od (hexdump 可选，但至少需要一个 hex 转储工具)"
  exit 1
fi
OD_AN=0
if [ "$HEXTOOL" = "od" ] && (echo x | od -An -v -tx1 >/dev/null 2>&1); then
  OD_AN=1
fi

# 任意 stdin → 连续小写 hex 串，等价于 hexdump -v -e '16/1 "%02x"' | tr -d '\n'
hex_stream() {
  if [ "$HEXTOOL" = "hexdump" ]; then
    hexdump -v -e '16/1 "%02x"' 2>/dev/null | tr -d '\n'
  elif [ "$OD_AN" = "1" ]; then
    od -An -v -tx1 2>/dev/null | tr -d ' \n'
  else
    od -v -tx1 2>/dev/null | sed 's/^[0-7][0-7]* *//' | tr -d ' \n'
  fi
}

# 运行环境自检（每次启动都落日志，排障先看这一行）
EUID_N=$(id -u 2>/dev/null)
case "$EUID_N" in ''|*[!0-9]*) EUID_N=-1 ;; esac
MMF_PERM_FATAL=${MMF_PERM_FATAL:-1}
log "boot: euid=$EUID_N id=$(id 2>/dev/null) xtool=$HEXTOOL od_an=$OD_AN dir=$DIR self_mem=$([ -r /proc/self/mem ] && echo ok || echo denied)"

# ---------------- PID / heap ----------------
pick_pid() {
  _n=$1
  _v=$(pidof "$_n" 2>/dev/null)
  [ -n "$_v" ] && { echo "${_v%% *}"; return 0; }
  for _d in /proc/[0-9]*; do
    [ -r "$_d/cmdline" ] || continue
    _c=$(tr '\0' '\n' < "$_d/cmdline" 2>/dev/null | head -1)
    case "$_c" in
      *"$_n"*) echo "${_d#/proc/}"; return 0 ;;
    esac
  done
  for _d in /proc/[0-9]*; do
    _c=$(awk '{n=$0; sub(/^[0-9]+ \(/,"",n); sub(/\).*/,"",n); print n}' "$_d/stat" 2>/dev/null)
    [ -n "$_c" ] || continue
    case "$_c" in
      "$_n") echo "${_d#/proc/}"; return 0 ;;
    esac
  done
  return 1
}

ensure_proc() {
  if [ -n "$PID" ] && [ -r "/proc/$PID/maps" ]; then return 0; fi
  PID=""
  START=0
  END=0
  rm -f "$ADDRF"
  PID=$(pick_pid "$PROC")
  [ -z "$PID" ] && return 1
  _H=$(grep heap "/proc/$PID/maps" 2>/dev/null | head -1)
  [ -z "$_H" ] && { PID=""; return 1; }
  _SA=$(echo "$_H" | cut -d- -f1)
  _EA=$(echo "$_H" | cut -d- -f2 | cut -d' ' -f1)
  case "$_SA" in ''|*[!0-9a-fA-F]*) PID=""; return 1 ;; esac
  case "$_EA" in ''|*[!0-9a-fA-F]*) PID=""; return 1 ;; esac
  START=$((0x$_SA))
  END=$((0x$_EA))
  [ "$END" -le "$START" ] && { PID=""; return 1; }
  return 0
}

# ---------------- 窗口抓取（页对齐） ----------------
# $1 任意绝对地址；$2 期望窗口字节数（缺省 WINDOW）
# 结果：PA=页对齐起始地址，WIN 落盘
win_grab() {
  _A=$1
  _W=${2:-$WINDOW}
  case "$_A" in ''|*[!0-9]*) return 1 ;; esac
  case "$_W" in ''|*[!0-9]*) _W=$WINDOW ;; esac
  [ "$_W" -lt 8192 ] && _W=8192
  [ "$_W" -gt "$WINDOW" ] && _W=$WINDOW
  PA=$(( _A / 4096 * 4096 ))
  [ "$PA" -lt "$START" ] && PA=$START
  [ "$PA" -ge "$END" ] && return 1
  _PAGES=$(( _W / 4096 + 2 ))
  dd if="/proc/$PID/mem" bs=4096 skip=$(( PA / 4096 )) count=$_PAGES 2>/dev/null \
    | head -c "$_W" > "$WIN"
  [ -s "$WIN" ] || return 1
  _N=$(wc -c < "$WIN" | tr -d ' ')
  [ "$_N" -ge 16384 ] || return 1
  hex_stream < "$WIN" > "$HEXF"
  [ -s "$HEXF" ] || return 1
  return 0
}

# ---------------- 窗内挑帧 ----------------
scan_pick() {
  : > "$PICKF"
  _WINB=$(wc -c < "$WIN" 2>/dev/null | tr -d ' ')
  grep -bo "ffd8ffe000104a46" "$HEXF" 2>/dev/null | cut -d: -f1 > "$SOIF"
  if [ ! -s "$SOIF" ]; then
    DIAG="soi=0 win=${_WINB:-0}"
    return 1
  fi
  grep -bo "ffd9" "$HEXF" 2>/dev/null | cut -d: -f1 > "$EOIF"
  if [ ! -s "$EOIF" ]; then
    DIAG="soi=$(wc -l < "$SOIF" | tr -d ' ') eoi=0 win=${_WINB:-0}"
    return 1
  fi
  awk -v minl="$MIN_LEN" -v maxl="$MAX_LEN" -v maxc="$MAX_CAND" '
    FNR==NR { if ($1 % 2 == 0) e[++ne]=$1+0; next }
    { if ($1 % 2 == 0) s[++ns]=$1+0 }
    END {
      got=0
      for (i=ns; i>=1 && got<maxc; i--) {
        eo=0
        for (j=1; j<=ne; j++) { if (e[j] > s[i]) { eo=e[j]; break } }
        if (eo==0) continue
        len=(eo + 4 - s[i]) / 2
        if (len < minl || len > maxl) continue
        printf "%d %d\n", s[i]/2, len
        got++
      }
    }' "$EOIF" "$SOIF" 2>/dev/null > "$PICKF"
  _F=$(head -1 "$SOIF" 2>/dev/null | tr -d ' ')
  case "$_F" in ''|*[!0-9]*) _F=0 ;; esac
  DIAG="cand=$(wc -l < "$PICKF" 2>/dev/null | tr -d ' ') soi=$(wc -l < "$SOIF" | tr -d ' ')" \
" eoi=$(wc -l < "$EOIF" | tr -d ' ') firstsoi=$(( _F / 2 )) win=${_WINB:-0}"
  [ -s "$PICKF" ] || return 1
  cat "$PICKF"
}

# ---------------- 发帧 ----------------
emit_frame() {
  _PA=$1; _REL=$2; _LEN=$3
  tail -c +$(( _REL + 1 )) "$WIN" | head -c "$_LEN" > "$FRAMEF"
  _N=$(wc -c < "$FRAMEF" | tr -d ' ')
  case "$_N" in ''|*[!0-9]*) return 1 ;; esac
  [ "$_N" = "$_LEN" ] || return 1
  [ "$_N" -lt "$MIN_LEN" ] && return 1
  [ "$_N" -gt "$MAX_LEN" ] && return 1
  _HD=$(head -c 8 "$FRAMEF" | hex_stream)
  [ "$_HD" = "ffd8ffe000104a46" ] || return 1
  _TL=$(tail -c 2 "$FRAMEF" | hex_stream)
  [ "$_TL" = "ffd9" ] || return 1
  # 输出一帧：ASCII 长度行 + 原始 JPEG
  echo "MMF $_N"
  cat "$FRAMEF"
  echo "$(( _PA + _REL )) $_N" > "$ADDRF"
  cp -f "$FRAMEF" "$LASTF" 2>/dev/null
  return 0
}

# 对一个页对齐窗口：挑帧并输出
try_window() {
  DIAG=""
  _W=${2:-$WINDOW}
  win_grab "$1" "$_W" || { DIAG="win_grab_fail"; return 1; }
  scan_pick >/dev/null 2>&1
  [ -s "$PICKF" ] || return 1
  while read -r _REL _LEN; do
    [ -z "$_REL" ] && continue
    emit_frame "$PA" "$_REL" "$_LEN" && return 0
  done < "$PICKF"
  DIAG="$DIAG emit_fail"
  return 1
}

# 整堆块扫描找最近的严格头
scan_heap_for_addr() {
  _P=$END
  while [ "$_P" -gt "$START" ]; do
    _S=$(( _P - SCAN_BLOCK - 4096 ))
    [ "$_S" -lt "$START" ] && _S=$START
    _C=$(( (_P - _S) / 4096 ))
    [ "$_C" -le 0 ] && break
    dd if="/proc/$PID/mem" bs=4096 skip=$(( _S / 4096 )) count=$_C 2>/dev/null \
      | hex_stream > "$HEXF"
    if [ -s "$HEXF" ]; then
      _X=$(grep -bo "ffd8ffe000104a46" "$HEXF" 2>/dev/null | cut -d: -f1 \
           | awk 'BEGIN{m=-1}{if($1>m)m=$1}END{if(m>=0)print m}')
      case "$_X" in ''|*[!0-9]*) _X="" ;; esac
      if [ -n "$_X" ]; then
        echo $(( _S + _X / 2 ))
        return 0
      fi
    fi
    _P=$_S
  done
  return 1
}

# ---------------- 权限自检 ----------------
# 一次性检查：能不能真的读 /proc/<pid>/mem。非 root 且无 ptrace 权限时
# 直接在日志里写清 euid/pid/失败原因，并按 MMF_PERM_FATAL 明确退出，
# 绝不再"空转取不到帧"让上层猜。
perm_checked=0
probe_perm() {
  [ -z "$PID" ] && return 1
  if dd if="/proc/$PID/mem" bs=4096 skip=$(( START / 4096 )) count=1 of=/dev/null 2>/dev/null; then
    log "perm ok: euid=$EUID_N pid=$PID heap=$START-$END mem=readable"
    return 0
  fi
  log "FATAL PERM: euid=$EUID_N pid=$PID 读 /proc/$PID/mem 被拒（需 root 或同 uid+ptrace；请用 30510 以 root 拉起）"
  return 1
}

# ---------------- 单次取帧 ----------------
grab_once() {
  ensure_proc || { DIAG="no_pid"; return 1; }
  if [ "$perm_checked" = "0" ]; then
    perm_checked=1
    log "pid ok: pid=$PID proc=$PROC heap=$START-$END euid=$EUID_N"
    if ! probe_perm; then
      if [ "$MMF_PERM_FATAL" = "1" ]; then
        log "exit 3: /proc/$PID/mem denied (euid=$EUID_N pid=$PID)"
        exit 3
      fi
    fi
  fi

  # 快路径：地址+长度缓存，小窗直读
  if [ -s "$ADDRF" ]; then
    _A=; _L=
    read -r _A _L < "$ADDRF"
    case "$_A" in ''|*[!0-9]*) _A="" ;; esac
    if [ -n "$_A" ]; then
      case "$_L" in ''|*[!0-9]*) _L=$MAX_LEN ;; esac
      _W=$(( _L + 8192 ))
      _Q=$(( _A % 4096 ))
      for _C in "$_A" $(( _A - _Q )) $(( _A - _Q - 4096 )) $(( _A - _Q + 4096 )); do
        [ "$_C" -le 0 ] && continue
        try_window "$_C" "$_W" && return 0
      done
    fi
  fi

  # 中路径：缓存地址附近按全窗口重试
  if [ -s "$ADDRF" ]; then
    read -r _A _L < "$ADDRF" 2>/dev/null
    case "$_A" in ''|*[!0-9]*) _A="" ;; esac
    if [ -n "$_A" ]; then
      _Q=$(( _A % 4096 ))
      try_window $(( _A - _Q )) "$WINDOW" && return 0
    fi
  fi

  # 慢路径：整堆扫描
  _A2=$(scan_heap_for_addr) || { DIAG="scan_miss"; return 1; }
  try_window "$_A2" "$WINDOW" && return 0
  DIAG="heap_grab_fail $DIAG"
  return 1
}

# ---------------- 帧驱动（srframe.sh 同款） ----------------
fails=0
frame_one() {
  if grab_once; then
    fails=0
    echo 0 > "$FAILN" 2>/dev/null
    return 0
  fi
  fails=$(( fails + 1 ))
  echo "$fails" > "$FAILN" 2>/dev/null
  log "FAIL n=$fails diag=$DIAG pid=${PID:-?}"
  # 取帧失败重发旧帧保活（5 s 内的上一帧），避免车机端误判断流
  if [ -s "$LASTF" ]; then
    _N=$(wc -c < "$LASTF" | tr -d ' ')
    case "$_N" in
      ''|*[!0-9]*) : ;;
      *) echo "MMF $_N"; cat "$LASTF" ;;
    esac
  fi
  return 1
}

# --loop N：一个进程里连取 N 帧（mmstream.sh 用，省掉每帧一层 sh fork）
# --loop 0：无限连取，给 PER=0 长连接用
if [ "$1" = "--loop" ]; then
  LIM=$2
  [ -n "$LIM" ] || LIM=1
  if [ "$LIM" = "0" ]; then
    log "loop start unlimited interval=$INTERVAL"
    while : ; do
      frame_one || :
      sleep "$INTERVAL"
    done
  else
    log "loop start n=$LIM interval=$INTERVAL"
    i=0
    while [ "$i" -lt "$LIM" ]; do
      frame_one || :
      i=$(( i + 1 ))
      [ "$i" -lt "$LIM" ] && sleep "$INTERVAL"
    done
    exit 0
  fi
else
  frame_one
fi
