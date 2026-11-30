#!/bin/sh
# p7show 仪表小地图单帧抓取（i.MX6 仪表 172.20.1.40，由 30510 RPC 通道以 root shell 执行）
# 输出：META=<SOI绝对地址>:<帧字节数> + base64(已裁剪 JPEG) + EOJ
#
# v3（2026-11-27，按测试端要求改造判据）：
#   1) 帧判据不再"命中 ff d8 ff e0 就 dump"，改为三重校验：
#      a. SOI 后必须紧跟合法段标记 00 10 4a 46（APP0 段长 16 + "JF" 标识）
#         即窗口内必须匹配 ff d8 ff e0 00 10 4a 46 这个 8 字节严格头
#      b. 头之后必须能扫到 ff d9
#      c. 帧长（ff d9 末字节 - ff d8 首字节）必须落在 5 KB ~ 200 KB
#      只有三条同时满足才回传，RGB565 像素里偶发的 ff d8 ff e0 会被严格头直接排除
#   2) 多候选：一次扫描取最近 MAX_CAND 个严格头，逐个验，最近的合法帧优先
#   3) 页对齐偏移回退：所有读取都以 4096 页对齐发起，窗口内再定位相对偏移，
#      地址漂移/页内偏移失配时自动向下对齐重抓，绝对地址由 PA + REL 回填
#   4) 脚本侧直接裁剪出 JPEG 再 base64，回包只含帧本体，不再搬 64 KB 垃圾窗口
#
# 历史（beta6~beta8，保留有效部分）：
#   - ADDR 快速路径：App 缓存上一帧 SOI 地址，命中则跳过整堆扫描（6s+ → 0.3s 级）
#   - 块扫描兜底：地址失效时按 SCAN_BLOCK 大块读堆再定位
#
# 错误码：
#   ERR=NOPID     进程不存在
#   ERR=NOMAPS    读不到 heap 映射
#   ERR=BADHEAP   heap 区间非法
#   ERR=NOFRAME   窗口/扫描内没有任何满足三重校验的候选
#   ERR=TOOLS     缺 dd/hexdump/grep/awk/base64

PROC=${PROC:-ECluster}
MIN_LEN=${MIN_LEN:-5120}          # 帧长下限 5 KB
MAX_LEN=${MAX_LEN:-204800}        # 帧长上限 200 KB
SCAN_BLOCK=${SCAN_BLOCK:-262144}
ADDR=${ADDR:-}
MAX_CAND=${MAX_CAND:-4}
# 窗口 = 200 KB 上限 + 8 KB 余量，页对齐（52 页）
WINDOW=${WINDOW:-212992}
WIN=/tmp/mm_win.bin
HEXF=/tmp/mm_win.hex
SOIF=/tmp/mm_soi.txt
EOIF=/tmp/mm_eoi.txt
FRAMEF=/tmp/mm_frame.jpg
PICKF=/tmp/mm_pick.txt
# 失败诊断串（v1.1）：只在 ERR 行里回传，禁止把整段 hex / 像素数据带进 App 日志
DIAG=""

for _t in dd hexdump grep awk base64 tr cut head tail; do
  command -v "$_t" >/dev/null 2>&1 || { echo "ERR=TOOLS missing=$_t"; exit 1; }
done

# PID 获取三级兜底（beta10）：pidof -> /proc/<pid>/cmdline -> /proc/<pid>/stat comm
# P0 实测：仪表 ECluster 的 cmdline 为空、ps 显示为 [ECluster]，前两级必然落空，comm 是唯一稳定来源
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
PID=$(pick_pid "$PROC")
[ -z "$PID" ] && { echo "ERR=NOPID PROC=$PROC"; exit 1; }

H=$(grep heap /proc/$PID/maps 2>/dev/null | head -1)
[ -z "$H" ] && { echo "ERR=NOMAPS"; exit 1; }

START=$((0x$(echo "$H" | cut -d- -f1)))
END=$((0x$(echo "$H" | cut -d- -f2 | cut -d' ' -f1)))
[ $END -le $START ] && { echo "ERR=BADHEAP"; exit 1; }

# ---- 窗口抓取：一律页对齐 ----
# $1 = 任意绝对地址；对齐到页首后抓 WINDOW，窗口内定位由 scan_pick 负责
# 输出 PA（页对齐起始地址）到全局变量 PA
win_grab() {
  _A=$1
  case "$_A" in ''|*[!0-9]*) return 1 ;; esac
  PA=$(( _A / 4096 * 4096 ))
  [ $PA -lt $START ] && PA=$START
  [ $PA -ge $END ] && return 1
  dd if=/proc/$PID/mem bs=4096 skip=$(( PA / 4096 )) \
     count=$(( WINDOW / 4096 + 2 )) 2>/dev/null | head -c $WINDOW > "$WIN"
  [ -s "$WIN" ] || return 1
  hexdump -v -e '16/1 "%02x"' "$WIN" 2>/dev/null | tr -d '\n' > "$HEXF" 2>/dev/null
  [ -s "$HEXF" ] || return 1
  return 0
}

# ---- 在窗口 hex 流里挑合法帧 ----
# 三重校验：严格头 ff d8 ff e0 00 10 4a 46 + 后续 ff d9 + 帧长区间
# 输出每行："<窗口内相对偏移> <帧长>"，最近的候选在前
scan_pick() {
  : > "$PICKF"          # 先清空，避免上次候选残留被误用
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
  # 失败诊断：候选数 / SOI 数 / EOI 数 / 首个 SOI 偏移 / 窗口字节数
  # 只回传这几项，避免把整段 hex 或像素数据带进 App 日志
  _F=$(head -1 "$SOIF" 2>/dev/null | tr -d ' ')
  case "$_F" in ''|*[!0-9]*) _F=0 ;; esac
  DIAG="cand=$(wc -l < "$PICKF" 2>/dev/null | tr -d ' ')" \
" soi=$(wc -l < "$SOIF" | tr -d ' ') eoi=$(wc -l < "$EOIF" | tr -d ' ')" \
" firstsoi=$(( _F / 2 )) win=${_WINB:-0}"
  [ -s "$PICKF" ] || return 1
  cat "$PICKF"
}

# ---- 回传一帧：裁剪 + base64 ----
emit_frame() {
  _PA=$1; _REL=$2; _LEN=$3
  tail -c +$(( _REL + 1 )) "$WIN" | head -c "$_LEN" > "$FRAMEF"
  _N=$(wc -c < "$FRAMEF" | tr -d ' ')
  # 二次确认裁剪结果（防止 tail/head 行为差异造成短帧）
  [ "$_N" = "$_LEN" ] || return 1
  case "$_N" in ''|*[!0-9]*) return 1 ;; esac
  [ "$_N" -lt "$MIN_LEN" ] && return 1
  [ "$_N" -gt "$MAX_LEN" ] && return 1
  # 严格头 + EOI 复验（用 hex 前后各截一段）
  _HD=$(head -c 8 "$FRAMEF" | hexdump -v -e '8/1 "%02x"')
  [ "$_HD" = "ffd8ffe000104a46" ] || return 1
  _TL=$(tail -c 2 "$FRAMEF" | hexdump -v -e '2/1 "%02x"')
  [ "$_TL" = "ffd9" ] || return 1
  echo "META=$(( _PA + _REL )):$_N"
  base64 "$FRAMEF" | tr -d '\n'
  echo
  echo "EOJ"
  return 0
}

# ---- 对一个页对齐窗口：挑帧并回传 ----
try_window() {
  DIAG=""
  win_grab "$1" || { DIAG="win_grab_fail"; return 1; }
  # 候选结果写入 $PICKF（不用命令替换，否则 DIAG 无法回传到父 shell）
  scan_pick >/dev/null 2>&1
  [ -s "$PICKF" ] || return 1
  rm -f /tmp/mm_ok.flag
  while read -r _REL _LEN; do
    [ -z "$_REL" ] && continue
    if emit_frame "$PA" "$_REL" "$_LEN"; then
      # 已输出成功，标记并退出
      : > /tmp/mm_ok.flag
      break
    fi
  done < "$PICKF"
  [ -s /tmp/mm_ok.flag ] && { rm -f /tmp/mm_ok.flag; return 0; }
  DIAG="$DIAG emit_fail"
  return 1
}

# ---- 整堆块扫描：找最近的严格头，输出其绝对地址 ----
# 严格头 8 字节，随机数据命中概率极低，扫到的基本就是真帧头
scan_heap_for_addr() {
  _P=$END
  while [ $_P -gt $START ]; do
    _B=$_P
    _S=$(( _B - SCAN_BLOCK - 4096 ))
    [ $_S -lt $START ] && _S=$START
    _C=$(( (_B - _S) / 4096 ))
    [ $_C -le 0 ] && break
    dd if=/proc/$PID/mem bs=4096 skip=$(( _S / 4096 )) count=$_C 2>/dev/null \
      | hexdump -v -e '16/1 "%02x"' 2>/dev/null | tr -d '\n' > "$HEXF" 2>/dev/null
    if [ -s "$HEXF" ]; then
      _X=$(grep -bo "ffd8ffe000104a46" "$HEXF" 2>/dev/null | cut -d: -f1 \
           | awk 'BEGIN{m=-1}{if($1>m)m=$1}END{if(m>=0)print m}')
      case "$_X" in ''|*[!0-9]*) _X="" ;; esac
      if [ -n "$_X" ]; then
        rm -f "$HEXF"
        echo $(( _S + _X / 2 ))
        return 0
      fi
    fi
    _P=$_S
  done
  rm -f "$HEXF"
  return 1
}

# ================= 主流程 =================

# 1) 快速路径：缓存地址 + 页内偏移回退（地址漂移一页内也能命中）
if [ -n "$ADDR" ]; then
  case "$ADDR" in
    *[!0-9]*) : ;;
    *)
      _Q=$(( ADDR % 4096 ))
      for _C in "$ADDR" $(( ADDR - _Q )) $(( ADDR - _Q - 4096 )) $(( ADDR - _Q + 4096 )); do
        [ "$_C" -le 0 ] && continue
        try_window "$_C" && exit 0
      done
      ;;
  esac
fi

# 2) 兜底：整堆扫描定位严格头后再抓窗口
A=$(scan_heap_for_addr) || { echo "ERR=NOFRAME STAGE=SCAN DIAG=scan_miss $DIAG"; exit 1; }
try_window "$A" || { echo "ERR=NOFRAME STAGE=GRAB A=$A DIAG=$DIAG"; exit 1; }
exit 0
