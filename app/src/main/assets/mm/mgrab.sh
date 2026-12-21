#!/system/bin/sh
# VER=mgrab-v2.4-b35
############################################################
# mgrab.sh v2.4 (VER=mgrab-v2.4-b35)
# 仪表侧小地图取帧：/dev/shm/carservice/ECluster 环形缓冲读取最新 JPEG
#   + busybox httpd 静态供帧（GET /frame.jpg）
#
# 红线：仅手工/30510 短命令拉起，绝不写任何开机自启 / 重启拉起链路
#
# 文件布局（实测）:
#   0x000  COMM 头；0x008 seq(u32)；0x010 ring_size(u32=0x400000)；0x014 w(u32)
#   0x364 起为数据环（BASE=868）；w 按写入字节推进
#   记录 = 16B 记录前缀 + 负载；前缀 u32:
#     u1 = 记录总长 - 4；u2 = 0xaaaa0003；u3 = 类型；u4 = 负载长度（JPEG 记录 u4=JPEG 长度）
#   JPEG 记录: u3=0x416fa61d、u1=u4+12、prefix+16 起为 JPEG（FFD8FF..FFD9）
#   其他记录（JSON 元数据等）: u3 不同，u1+4 同样等于记录总长，可按 u1 直接跳过
#   导航活跃期环内约 7~10 帧 JPEG/s，中间夹少量 <1KB 元数据记录，不能在 w 末端硬找 JPEG。
#
# 取帧策略（beta35 实车 i.MX6 高负载优化）:
#   - 启动/失步时用窗口扫描（od -j 读环窗口 + awk 找固定特征 0300aaaa1da67041）找到最新 JPEG，
#     并把游标定位到其记录末尾；
#   - 之后按记录前缀 u1+4 **逐条向后走**（每条约 1 次 od -j 16B，~10ms），
#     元数据直接跳过，JPEG 记录只保留最新一条；只对最新 JPEG 做 tail|head 提取+原子 mv。
#   - 头部 od -j 8 -N 16 单进程读（~10ms）；纯等待时自适应 20ms/120ms 睡眠。
#
# 用法 :
#   sh mgrab.sh serve     常驻：采集循环 + httpd（推荐）
#   sh mgrab.sh lo        仅采集循环，不起 httpd（调试用）
#   sh mgrab.sh once      读一帧落盘后退出（自检用）
#   sh mgrab.sh status    打印状态
#   sh mgrab.sh stop      停止
#
# 环境变量 : PORT=18080  INTERVAL=0.01  IDLE_INTERVAL=0.12  MGRAB_DIR=/data/local/tmp/mgrab
# HTTP 接口 : GET http://<仪表IP>:<PORT>/frame.jpg  -> 200 image/jpeg
#             首帧未就绪 -> 404（busybox httpd 默认）
############################################################

PORT=${PORT:-18080}
INTERVAL=${INTERVAL:-0.01}
IDLE_INTERVAL=${IDLE_INTERVAL:-0.12}
MGRAB_VER=mgrab-v2.4-b35

D=${MGRAB_DIR:-/data/local/tmp/mgrab}
WWW=$D/www
CUR=$WWW/frame.jpg
STATE=$D/state
WINHEX=$D/win.hex
LOG=$D/mgrab.log
PIDF=$D/mgrab.pid
HPIDF=$D/httpd.pid

F=/dev/shm/carservice/ECluster
R=4194304
BASE=868
MINLEN=1024
MAXLEN=524288
U2_EXPECT=2863267843      # 0xaaaa0003
U3_JPEG=1097901597        # 0x416fa61d
PATHEX=0300aaaa1da67041

mkdir -p "$D" "$WWW" 2>/dev/null || exit 1

log() { echo "$(date '+%m-%d %H:%M:%S' 2>/dev/null) $*" >> "$LOG"; }

# 读取数据环 [rr_p, rr_p+rr_l)：rr_p 为环内相对偏移，跨文件尾部自动分段
ring_read() {
  rr_p=$1; rr_l=$2
  [ "$rr_l" -le 0 ] 2>/dev/null && return 1
  if [ $((rr_p + rr_l)) -le "$R" ]; then
    tail -c +$((BASE + rr_p + 1)) "$F" 2>/dev/null | head -c "$rr_l"
  else
    rr_l1=$((R - rr_p)); rr_l2=$((rr_l - rr_l1))
    tail -c +$((BASE + rr_p + 1)) "$F" 2>/dev/null | head -c "$rr_l1"
    tail -c +$((BASE + 1)) "$F" 2>/dev/null | head -c "$rr_l2"
  fi
}

# 读前缀 16B 输出 4 个 u32（不跨环尾走 od -j 单进程）
prefix_u32() {
  pu_p=$1
  if [ $((pu_p + 16)) -le "$R" ]; then
    od -An -tu4 -j $((BASE + pu_p)) -N 16 "$F" 2>/dev/null
  else
    ring_read "$pu_p" 16 2>/dev/null | od -An -tu4 2>/dev/null
  fi
}

head3_hex() {
  h3_p=$1
  if [ $((h3_p + 3)) -le "$R" ]; then
    od -An -tx1 -j $((BASE + h3_p)) -N 3 "$F" 2>/dev/null | tr -d ' \n'
  else
    ring_read "$h3_p" 3 2>/dev/null | od -An -tx1 2>/dev/null | tr -d ' \n'
  fi
}

tail2_hex() {
  t2_p=$1
  if [ $((t2_p + 2)) -le "$R" ]; then
    od -An -tx1 -j $((BASE + t2_p)) -N 2 "$F" 2>/dev/null | tr -d ' \n'
  else
    ring_read "$t2_p" 2 2>/dev/null | od -An -tx1 2>/dev/null | tr -d ' \n'
  fi
}

read_hdr() {
  set -- $(od -An -tu4 -j 8 -N 16 "$F" 2>/dev/null)
  H_SEQ=$1; H_WS=$2; H_RS=$3; H_W=$4
  case "$H_SEQ" in ''|*[!0-9]*) return 1 ;; esac
  case "$H_W" in ''|*[!0-9]*) return 1 ;; esac
  return 0
}

# 兜底：在结束于 SL_END 的窗口内找最新完整 JPEG（固定特征 → 前缀 u32 → SOI/EOI 校验）
scan_latest() {
  FOUND_END=-1
  for sl_w in 32768 65536 131072 262144 524288; do
    sl_st=$(( (SL_END - sl_w + R) % R ))
    if [ $((sl_st + sl_w)) -le "$R" ]; then
      od -An -v -tx1 -j $((BASE + sl_st)) -N "$sl_w" "$F" 2>/dev/null | tr -d ' \n' > "$WINHEX" 2>/dev/null
    else
      sl_p1=$((R - sl_st)); sl_p2=$((sl_w - sl_p1))
      { od -An -v -tx1 -j $((BASE + sl_st)) -N "$sl_p1" "$F" 2>/dev/null
        od -An -v -tx1 -j "$BASE" -N "$sl_p2" "$F" 2>/dev/null; } | tr -d ' \n' > "$WINHEX" 2>/dev/null
    fi
    sl_offs=$(awk -v p="$PATHEX" '{ s=$0; st=0; while (length(s)>0) { i=index(s,p); if (i==0) break; print int((st+i-1)/2); st += i + length(p) - 1; s = substr(s, i+length(p)); } }' "$WINHEX" 2>/dev/null)
    for sl_o in $sl_offs; do
      [ -z "$sl_o" ] && continue
      sl_pp=$(( (sl_st + sl_o - 4 + R) % R ))
      set -- $(prefix_u32 "$sl_pp")
      sl_u1=$1; sl_len=$4
      case "$sl_len" in ''|*[!0-9]*) continue ;; esac
      [ "$sl_len" -lt "$MINLEN" ] && continue
      [ "$sl_len" -gt "$MAXLEN" ] && continue
      [ "$sl_u1" = "$((sl_len + 12))" ] || continue
      sl_jp=$(( (sl_pp + 16) % R ))
      [ "$(head3_hex "$sl_jp")" = "ffd8ff" ] || continue
      sl_tp=$(( (sl_jp + sl_len - 2) % R ))
      [ "$(tail2_hex "$sl_tp")" = "ffd9" ] || continue
      FOUND_START=$sl_pp
      FOUND_LEN=$sl_len
      FOUND_END=$(( (sl_pp + 16 + sl_len) % R ))
    done
    [ "$FOUND_END" -ge 0 ] && return 0
  done
  return 1
}

# 从 WK_CUR 沿记录前缀向后走到 WK_END：元数据跳过，JPEG 只记最新一条
# 返回 0=正常（可能无新 JPEG，FOUND_END=-1）；2=前缀失步，需要 scan_latest
walk_records() {
  WK_NEXT=$WK_CUR
  FOUND_END=-1
  wk_steps=0
  while [ "$wk_steps" -lt 128 ]; do
    wk_d=$(( (WK_END - WK_NEXT + R) % R ))
    [ "$wk_d" -lt 20 ] && break
    set -- $(prefix_u32 "$WK_NEXT")
    wk_u1=$1; wk_u2=$2; wk_u3=$3; wk_u4=$4
    [ "$wk_u2" = "$U2_EXPECT" ] || return 2
    case "$wk_u1" in ''|*[!0-9]*) return 2 ;; esac
    wk_total=$((wk_u1 + 4))
    [ "$wk_total" -lt 20 ] && return 2
    [ "$wk_total" -gt 1048576 ] && return 2
    [ "$wk_total" -gt "$wk_d" ] && break
    if [ "$wk_u3" = "$U3_JPEG" ] && [ "$wk_u4" = "$((wk_total - 16))" ] \
       && [ "$wk_u4" -ge "$MINLEN" ] && [ "$wk_u4" -le "$MAXLEN" ]; then
      FOUND_START=$WK_NEXT
      FOUND_LEN=$wk_u4
      FOUND_END=$(( (WK_NEXT + wk_total) % R ))
    fi
    WK_NEXT=$(( (WK_NEXT + wk_total) % R ))
    wk_steps=$((wk_steps + 1))
  done
  return 0
}

# 从 FOUND_START/FOUND_LEN 提取 JPEG 到 www/frame.jpg（原子改名）
extract_frame() {
  ef_ps=$(( (FOUND_START + 16) % R ))
  ring_read "$ef_ps" "$FOUND_LEN" > "$CUR.tmp" 2>/dev/null
  mv -f "$CUR.tmp" "$CUR" 2>/dev/null || return 1
  return 0
}

# ---------- HTTP 供帧（busybox httpd） ----------
HTTPD=""
HPID=""
find_httpd() {
  for h_x in /sbin/httpd /usr/sbin/httpd /bin/busybox; do
    if [ -x "$h_x" ]; then HTTPD=$h_x; return 0; fi
  done
  HTTPD=$(command -v httpd 2>/dev/null)
  [ -n "$HTTPD" ]
}

start_http() {
  [ -n "$HTTPD" ] || find_httpd || { log "httpd not found"; return 1; }
  for hd in /proc/[0-9]*; do
    hi=${hd#/proc/}
    [ "$hi" = "$$" ] && continue
    hc=""
    [ -r "$hd/cmdline" ] && hc=$(tr '\0' ' ' < "$hd/cmdline" 2>/dev/null)
    case "$hc" in
      *httpd*"-p $PORT"*"-h $WWW"*) kill -9 "$hi" 2>/dev/null ;;
    esac
  done
  if [ "$HTTPD" = "/bin/busybox" ]; then
    "$HTTPD" httpd -f -p "$PORT" -h "$WWW" >>"$D/httpd.log" 2>&1 </dev/null &
    HPID=$!
  else
    "$HTTPD" -f -p "$PORT" -h "$WWW" >>"$D/httpd.log" 2>&1 </dev/null &
    HPID=$!
  fi
  echo "$HPID" > "$HPIDF" 2>/dev/null
  log "httpd start pid=$HPID port=$PORT root=$WWW bin=$HTTPD"
}

# ---------- 采集循环 ----------
collect_loop() {
  cl_seen_w=0; cl_cursor=0; cl_need_scan=1; cl_last_jpeg_end=-1
  cl_err_t=0; cl_okn=0; cl_errn=0; cl_tick=0; cl_idle=0
  while :; do
    cl_got=0
    if read_hdr; then
      cl_end=$((H_W % R))
      if [ "$cl_need_scan" = "1" ] || [ "$H_W" != "$cl_seen_w" ]; then
        cl_did=0
        if [ "$cl_need_scan" = "0" ]; then
          WK_END=$cl_end; WK_CUR=$cl_cursor
          walk_records; wk_rc=$?
          if [ "$wk_rc" = "0" ]; then
            cl_cursor=$WK_NEXT
            cl_did=1
          else
            cl_need_scan=1
            log "resync seq=$H_SEQ w=$H_W cur=$cl_cursor rc=$wk_rc"
          fi
        fi
        if [ "$cl_need_scan" = "1" ]; then
          SL_END=$cl_end
          if scan_latest; then
            sc_start=$FOUND_START; sc_len=$FOUND_LEN; sc_end=$FOUND_END
            cl_cursor=$sc_end
            cl_need_scan=0
            cl_did=2
            # 从扫描到的 JPEG 末尾继续走到当前 w 末端，跳过尾部元数据
            WK_END=$cl_end; WK_CUR=$cl_cursor
            walk_records
            if [ "$?" = "0" ]; then cl_cursor=$WK_NEXT; else cl_need_scan=1; fi
            FOUND_START=$sc_start; FOUND_LEN=$sc_len; FOUND_END=$sc_end
          else
            cl_errn=$((cl_errn + 1))
            cl_now=$(date +%s 2>/dev/null)
            case "$cl_now" in ''|*[!0-9]*) cl_now=0 ;; esac
            if [ $((cl_now - cl_err_t)) -ge 2 ]; then
              cl_err_t=$cl_now
              log "scan_miss seq=$H_SEQ w=$H_W end=$cl_end err=$cl_errn"
            fi
          fi
        fi
        cl_seen_w=$H_W
        if [ "$cl_did" != "0" ] && [ "$FOUND_END" -ge 0 ] && [ "$FOUND_END" != "$cl_last_jpeg_end" ]; then
          # 热路径不再每帧 head/tail 校验（前缀 u2/u3/u1/u4 已由 walk/scan 校验；HTTP 客户端再做整帧校验）
          if extract_frame; then
            cl_last_jpeg_end=$FOUND_END
            cl_okn=$((cl_okn + 1))
            cl_got=1
            echo "$H_SEQ $FOUND_LEN $FOUND_START $FOUND_END" > "$STATE"
            if [ "$cl_okn" = "1" ] || [ $((cl_okn % 50)) = 0 ]; then
              log "frame seq=$H_SEQ len=$FOUND_LEN start=$FOUND_START end=$FOUND_END n=$cl_okn"
            fi
          else
            cl_errn=$((cl_errn + 1))
            cl_need_scan=1
            log "extract_fail seq=$H_SEQ len=$FOUND_LEN start=$FOUND_START"
          fi
        fi
      fi
    fi
    cl_tick=$((cl_tick + 1))
    if [ $((cl_tick % 50)) = 0 ] && [ -n "$HPID" ]; then
      if ! kill -0 "$HPID" 2>/dev/null; then
        log "httpd dead, restart"
        start_http
      fi
    fi
    if [ "$cl_got" = "1" ]; then
      cl_idle=0
      sleep "$INTERVAL" 2>/dev/null || sleep 1
    else
      cl_idle=$((cl_idle + 1))
      if [ "$cl_idle" -lt 12 ]; then
        sleep 0.02 2>/dev/null || sleep 1
      else
        sleep "$IDLE_INTERVAL" 2>/dev/null || sleep 1
      fi
    fi
  done
}

serve() {
  echo $$ > "$PIDF"
  echo "$MGRAB_VER" > "$D/ver"
  [ -f "$F" ] || log "warn: $F missing"
  rm -f "$CUR.tmp" 2>/dev/null
  start_http
  log "serve ver=$MGRAB_VER pid=$$ port=$PORT iv=$INTERVAL idle=$IDLE_INTERVAL"
  collect_loop
}

do_once() {
  read_hdr || { echo "FAIL no_header"; return 1; }
  SL_END=$((H_W % R))
  if scan_latest && extract_frame; then
    echo "$H_SEQ $FOUND_LEN $FOUND_START $FOUND_END" > "$STATE"
    echo "OK seq=$H_SEQ len=$FOUND_LEN start=$FOUND_START end=$FOUND_END w=$H_W -> $CUR"
    return 0
  fi
  echo "FAIL seq=$H_SEQ w=$H_W end=$SL_END"
  return 1
}

do_status() {
  echo "ver    : $(cat "$D/ver" 2>/dev/null)"
  echo "pid    : $(cat "$PIDF" 2>/dev/null) httpd=$(cat "$HPIDF" 2>/dev/null)"
  echo "state  : $(cat "$STATE" 2>/dev/null)"
  echo "frame  : $(wc -c < "$CUR" 2>/dev/null) bytes $CUR"
  echo "src    : $(od -An -tu4 -j 8 -N 16 "$F" 2>/dev/null)"
  echo "logs   :"
  tail -n 12 "$LOG" 2>/dev/null
}

do_stop() {
  for sf in "$PIDF" "$HPIDF"; do
    [ -f "$sf" ] || continue
    sp=$(cat "$sf" 2>/dev/null)
    case "$sp" in ''|*[!0-9]*) continue ;; esac
    kill "$sp" 2>/dev/null
  done
  for sd in /proc/[0-9]*; do
    si=${sd#/proc/}
    sc=""
    [ -r "$sd/cmdline" ] && sc=$(tr '\0' ' ' < "$sd/cmdline" 2>/dev/null)
    case "$sc" in
      *mgrab.sh*serve*|*mgrab.sh*lo*) kill -9 "$si" 2>/dev/null ;;
      *httpd*"-p $PORT"*"-h $WWW"*) kill -9 "$si" 2>/dev/null ;;
      *httpd*"-h $WWW"*"-p $PORT"*) kill -9 "$si" 2>/dev/null ;;
    esac
  done
  rm -f "$PIDF" "$HPIDF" 2>/dev/null
  echo "stopped"
}

case "$1" in
  serve) serve ;;
  lo)
    echo $$ > "$PIDF"
    echo "$MGRAB_VER" > "$D/ver"
    collect_loop
    ;;
  once) do_once ;;
  status) do_status ;;
  stop) do_stop ;;
  *) echo "usage: sh mgrab.sh {serve|lo|once|status|stop}" ;;
esac
