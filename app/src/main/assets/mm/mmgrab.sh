#!/system/bin/sh
# mmgrab.sh v32 —— 仪表侧小地图取帧（严格 SOI/EOI 裁剪 + 基址自愈 + 定周期补偿）
#
# v32 相对 v31 的增量：
#   * nc -w 3 → 1（接收端 EOF 收帧语义不变，仅收紧半开连接的阻塞上限）
#   * INTERVAL 下限 0.2s → 0.1s（配合桥侧 0.2s 节流放开）
#   * 失败/无帧期间不产生任何 30KB 类硬截断，帧长一律 [MIN_LEN,MAX_LEN]
#
# 与 v30（30KB 硬截断）的差异：
#   1) 不再硬截断：按 SOI(ff d8 ff) / 首个 EOI(ff d9) 精确裁剪，帧长须在 [MIN_LEN,MAX_LEN]
#   2) 不合格帧不推，保留上一帧（避免接收端 cropJpeg 整帧丢弃 → 画面卡死）
#   3) base.txt 写 "PID:ADDR"，ECluster 重启（PID 变化）直接重新定位
#   4) 定位前先做廉价判据（只读 3 字节判断基址是否仍指向 ff d8 ff）
#   5) 取消“重定位 3 次后永久放弃”，改指数退避 2/4/8/16/32/60s + 限频全堆扫描兜底
#   6) 采集周期定周期补偿（sleep = INTERVAL - 本轮耗时），默认 0.2s，最小 0.1s，支持小数
#   7) 砍 fork：窗口只读一次、md5 改 cmp、live.jpg 限频落盘、chmod 不再每帧做
#   8) nc 仍为短连接（不破坏接收端 EOF 收帧语义），-w 由 3 收到 1
#
# 用法：
#   sh mmgrab.sh                                 常驻循环
#   sh mmgrab.sh --once [--host IP] [--port N]   抓一帧推一次后退出（自检用）
#   sh mmgrab.sh --status                        打印当前状态
#
# 配置：/data/p7assist/probe/mmconf（HOST/PORT/INTERVAL/HB），命令行参数优先
# 输出：向 HOST:PORT 推裸 JPEG，每连接一帧，靠 EOF 收帧（与 MiniMapRxService 契约一致）

PROC=${PROC:-ECluster}
D=${MMDIR:-/data/p7assist}
OUT=${MM_OUT:-$D/log}
CONF=${MM_CONF:-$D/probe/mmconf}

HOST=${HOST:-172.20.1.45}
PORT=${PORT:-9999}
INTERVAL=${INTERVAL:-0.2}
HB=${HB:-5}

MIN_LEN=${MIN_LEN:-5120}
MAX_LEN=${MAX_LEN:-204800}
WINDOW_PAGES=${WINDOW_PAGES:-52}      # 52 * 4096 = 212992
STAGE1_PAGES=${STAGE1_PAGES:-16}      # 首轮只读 64KB，绝大多数帧够用
SCAN_BLOCK=${SCAN_BLOCK:-262144}      # 全堆扫描块 256KB
SCAN_STEPS=${SCAN_STEPS:-8}           # 单次 relocate 最多 8 块（2MB）
SCAN_BUDGET=${SCAN_BUDGET:-67108864}  # 扫描会话总预算 64MB
SCAN_COOL=${SCAN_COOL:-30}            # 扫描失败退避秒
MAX_BACKOFF=${MAX_BACKOFF:-60}
NC_W=${NC_W:-1}

# conf 先读，命令行参数后覆盖
if [ -f "$CONF" ]; then
  . "$CONF" 2>/dev/null
fi

ONCE=0
while [ $# -gt 0 ]; do
  case "$1" in
    --host) HOST=$2; shift 2 ;;
    --port) PORT=$2; shift 2 ;;
    --interval) INTERVAL=$2; shift 2 ;;
    --hb) HB=$2; shift 2 ;;
    --once) ONCE=1; shift ;;
    --status) ONCE=2; shift ;;
    *) shift ;;
  esac
done

mkdir -p "$OUT" 2>/dev/null
BF=$OUT/base.txt
PLOG=$OUT/push.log
LIVE=$OUT/live.jpg
ELOG=$OUT/mmgrab.out.log
RUN=/tmp/mmg.$$
WIN=$RUN.win
FRAMEF=$RUN.jpg

log() { echo "$*" >> "$ELOG" 2>/dev/null; }

# ---------- 时间（centisecond，无 fork） ----------
tick() {
  read _U _R < /proc/uptime 2>/dev/null
  if [ -z "$_U" ]; then T=0; return; fi
  _I=${_U%.*}
  _F=${_U#*.}
  [ "$_F" = "$_U" ] && _F=0
  while [ ${#_F} -gt 2 ]; do _F=${_F%?}; done
  while [ ${#_F} -lt 2 ]; do _F=${_F}0; done
  T=$((_I * 100 + _F))
}

# INTERVAL（秒，可小数）-> IC（centisecond）
ic_of() {
  _v=$1
  _i=${_v%.*}
  case "$_v" in
    *.*) _f=${_v#*.} ;;
    *) _f=0 ;;
  esac
  [ -z "$_i" ] && _i=0
  while [ ${#_f} -gt 2 ]; do _f=${_f%?}; done
  while [ ${#_f} -lt 2 ]; do _f=${_f}0; done
  IC=$((_i * 100 + _f))
  [ $IC -lt 10 ] && IC=10          # 下限 0.1s（100ms），防止 busybox 小数睡眠被压成 0
}
ic_of "$INTERVAL"

FLOAT_SLEEP=1
sleep 0.2 2>/dev/null || FLOAT_SLEEP=0
if [ $FLOAT_SLEEP -eq 0 ]; then
  IC=100
  echo "WARN float sleep unsupported, fallback interval=1s" >> "$ELOG" 2>/dev/null
fi

# hex 输出（od 优先，缺失时退 hexdump；两者都无则启动即报错）
HEXCMD=""
if command -v od >/dev/null 2>&1; then
  HEXCMD=od
elif command -v hexdump >/dev/null 2>&1; then
  HEXCMD=hexdump
fi
[ -z "$HEXCMD" ] && {
  echo "FATAL no od/hexdump, cannot scan memory" >> "$ELOG" 2>/dev/null
  exit 9
}
hex_stream() {
  if [ "$HEXCMD" = "od" ]; then
    od -An -v -tx1 2>/dev/null | tr -d ' \n'
  else
    hexdump -v -e '16/1 "%02x"' 2>/dev/null | tr -d ' \n'
  fi
}

sleep_cs() {
  _c=$1
  [ $_c -le 0 ] && return 0
  if [ $FLOAT_SLEEP -eq 0 ]; then sleep 1; return 0; fi
  _s=$((_c / 100))
  _r=$((_c % 100))
  [ $_r -lt 10 ] && _r="0$_r"
  sleep "$_s.$_r"
}

# ---------- 进程 / 基址 ----------
ensure_pid() {
  PID=$(pidof "$PROC" 2>/dev/null)
  [ -z "$PID" ] && return 1
  PID=${PID%% *}
  return 0
}

save_base() { echo "$PID:$B" > "$BF" 2>/dev/null; }

load_base() {
  B=0; BPID=""
  [ -f "$BF" ] || return 1
  _v=$(head -1 "$BF" 2>/dev/null | tr -d ' \r\n')
  [ -z "$_v" ] && return 1
  case "$_v" in
    *:*) BPID=${_v%%:*}; B=${_v#*:} ;;
    *) B=$_v ;;
  esac
  case "$B" in
    ''|*[!0-9]*) B=0; return 1 ;;
  esac
  [ "$B" -le 0 ] && return 1
  if [ -n "$BPID" ]; then
    case "$BPID" in
      *[!0-9]*) BPID=""; B=0; return 1 ;;
    esac
  fi
  return 0
}

# 廉价判据：只读 3 字节判断 B 处是否仍是 JPEG 头
head_at() {
  _a=$1
  _of=$((_a % 4096))
  _sk=$((_a / 4096))
  _h=$(dd if="/proc/$PID/mem" bs=4096 skip=$_sk count=1 2>/dev/null \
        | tail -c +$((_of + 1)) | head -c 3 | hex_stream)
  [ "$_h" = "ffd8ff" ]
}

# ---------- 取帧 ----------
# 从 B 读取窗口 → 精确裁剪 → 头尾校验；成功置 LEN/FRAMEF
grab_window() {
  _pages=$1
  _of=$((B % 4096))
  _sk=$((B / 4096))
  dd if="/proc/$PID/mem" bs=4096 skip=$_sk count=$_pages 2>/dev/null > "$WIN"
  [ -s "$WIN" ] || return 1
  tail -c +$((_of + 1)) "$WIN" 2>/dev/null | head -c $((MAX_LEN + 2)) > "$FRAMEF"
  [ -s "$FRAMEF" ] || return 1
  _e=$(hex_stream < "$FRAMEF" \
        | grep -bo "ffd9" 2>/dev/null \
        | awk -F: '$1 % 2 == 0 { print $1 / 2; exit }')
  [ -z "$_e" ] && return 1
  _len=$((_e + 2))
  if [ $_len -lt $MIN_LEN ] || [ $_len -gt $MAX_LEN ]; then
    LASTBAD="len=$_len"
    return 1
  fi
  tail -c +$((_of + 1)) "$WIN" 2>/dev/null | head -c $_len > "$FRAMEF"
  _hd=$(head -c 3 "$FRAMEF" 2>/dev/null | hex_stream)
  _tl=$(tail -c 2 "$FRAMEF" 2>/dev/null | hex_stream)
  if [ "$_hd" != "ffd8ff" ] || [ "$_tl" != "ffd9" ]; then
    LASTBAD="hd=$_hd tl=$_tl len=$_len"
    return 1
  fi
  LEN=$_len
  return 0
}

grab_once_frame() {
  LASTBAD=""
  grab_window $STAGE1_PAGES && return 0
  grab_window $WINDOW_PAGES && return 0
  return 1
}

# ---------- 重定位 ----------
# A：旧基址附近 ±2MB 内找 SOI（一次读取 + 一次扫描，避免逐块 fork）
reloc_window() {
  [ "$B" -le 4194304 ] && return 1
  _s=$((B - 2097152))
  _s=$((_s / 4096 * 4096))
  dd if="/proc/$PID/mem" bs=4096 skip=$((_s / 4096)) count=1024 2>/dev/null > "$WIN"
  [ -s "$WIN" ] || return 1
  _c=$(hex_stream < "$WIN" \
        | grep -bo "ffd8ff" 2>/dev/null \
        | awk -F: '$1 % 2 == 0 { print $1 / 2; exit }')
  [ -z "$_c" ] && return 1
  _keep=$B
  B=$((_s + _c))
  if grab_once_frame; then
    LASTRELOC="window +$((B - _keep))"
    save_base
    return 0
  fi
  B=$_keep
  return 1
}

# 取最大 rw 区（堆），供 B 使用
heap_region() {
  [ -r "/proc/$PID/maps" ] || return 1
  _best=0; _bs=0; _be=0
  while read -r _ln; do
    case "$_ln" in
      *" rw"*) ;;
      *) continue ;;
    esac
    _r=${_ln%% *}
    _s=$((0x${_r%%-*}))
    _e=$((0x${_r#*-}))
    if [ $((_e - _s)) -gt $_best ]; then
      _best=$((_e - _s)); _bs=$_s; _be=$_e
    fi
  done < "/proc/$PID/maps"
  [ $_best -le 1048576 ] && return 1
  RS=$_bs
  RE=$_be
  return 0
}

# B：限频全堆回退扫描（从高地址向低，块 256KB；单次最多 SCAN_STEPS 块，
#    会话总预算 SCAN_BUDGET，失败退避 SCAN_COOL 秒，可在 push.log/日志里观察）
reloc_heap() {
  heap_region || return 1
  if [ $SC_NEXT -gt 0 ] && [ $T -lt $SC_NEXT ]; then return 1; fi
  [ $SC_DONE -ge $SCAN_BUDGET ] && { SC_DONE=0; }
  _cur=$SC_CUR
  [ $_cur -le 0 ] && _cur=$RE
  [ $_cur -gt $RE ] && _cur=$RE
  _i=0
  while [ $_i -lt $SCAN_STEPS ]; do
    _lo=$((_cur - SCAN_BLOCK))
    [ $_lo -lt $RS ] && _lo=$RS
    [ $_lo -ge $_cur ] && break
    _sk=$((_lo / 4096))
    _cnt=$(((_cur - _lo) / 4096))
    [ $_cnt -le 0 ] && break
    dd if="/proc/$PID/mem" bs=4096 skip=$_sk count=$_cnt 2>/dev/null > "$WIN"
    SC_DONE=$((SC_DONE + _cnt * 4096))
    if [ -s "$WIN" ]; then
      _c=$(hex_stream < "$WIN" \
            | grep -bo "ffd8ff" 2>/dev/null \
            | awk -F: '$1 % 2 == 0 { print $1 / 2 }' | tail -1)
      if [ -n "$_c" ]; then
        _keep=$B
        B=$((_lo + _c))
        if grab_once_frame; then
          SC_CUR=0; SC_DONE=0; SC_NEXT=0
          LASTRELOC="heap @$B"
          save_base
          return 0
        fi
        B=$_keep
      fi
    fi
    _cur=$_lo
    _i=$((_i + 1))
  done
  SC_CUR=$_cur
  SC_NEXT=$((T + SCAN_COOL * 100))
  [ $_cur -le $RS ] && { SC_CUR=0; SC_DONE=0; }
  return 1
}

relocate() {
  if [ $RL_N -gt 1 ] && [ $T -lt $RL_AT ]; then return 1; fi
  if reloc_window; then
    RL_N=1; RL_AT=0; RL_B=2
    return 0
  fi
  if reloc_heap; then
    RL_N=1; RL_AT=0; RL_B=2
    return 0
  fi
  RL_N=$((RL_N + 1))
  RL_AT=$((T + RL_B * 100))
  RL_B=$((RL_B * 2))
  [ $RL_B -gt $MAX_BACKOFF ] && RL_B=$MAX_BACKOFF
  [ $RL_B -lt 2 ] && RL_B=2
  return 1
}

# ---------- 推送 ----------
push_frame() {
  _ch=1
  if [ -f "$LIVE" ] && cmp -s "$FRAMEF" "$LIVE" 2>/dev/null; then _ch=0; fi
  if [ $_ch -eq 1 ] || [ $((N % HB)) -eq 0 ]; then
    nc -w "$NC_W" "$HOST" "$PORT" < "$FRAMEF" 2>/dev/null
    C=$((C + 1))
    echo "PUSH c=$C len=$LEN ch=$_ch pid=$PID addr=$B" >> "$PLOG" 2>/dev/null
    if [ $_ch -eq 1 ] && [ $((N % HB)) -eq 0 ]; then
      cp -f "$FRAMEF" "$LIVE" 2>/dev/null   # 限频落盘（≈1 次/秒），减少 flash 写
    fi
    # push.log 轮转：5fps 下约 43 万行/天，超过 4000 行只留末 200 行（c 计数继续递增）
    if [ $((C % 4000)) -eq 0 ]; then
      tail -n 200 "$PLOG" > "$PLOG.t" 2>/dev/null && mv -f "$PLOG.t" "$PLOG" 2>/dev/null
    fi
  fi
  N=$((N + 1))
}

# ---------- 状态 ----------
N=0
C=0
LEN=0
FAILN=0
RL_N=1
RL_AT=0
RL_B=2
SC_CUR=0
SC_DONE=0
SC_NEXT=0
LASTBAD=""
LASTRELOC=""
tick

if [ $ONCE -eq 2 ]; then
  if ! ensure_pid; then echo "GRAB pid=none base=none"; exit 1; fi
  load_base || { echo "GRAB pid=$PID base=none"; exit 1; }
  echo "GRAB pid=$PID base=$B push=$(wc -l < "$PLOG" 2>/dev/null) host=$HOST port=$PORT interval=$INTERVAL"
  exit 0
fi

if [ $ONCE -eq 1 ]; then
  if ! ensure_pid; then echo "ok=0 reason=no_ecluster"; exit 0; fi
  if ! load_base; then
    B=8460036
    if ! relocate; then echo "ok=0 reason=no_base"; exit 0; fi
  fi
  if ! head_at "$B"; then
    if ! relocate; then echo "ok=0 reason=relocate_failed bad=$LASTBAD"; exit 0; fi
  fi
  if grab_once_frame; then
    nc -w "$NC_W" "$HOST" "$PORT" < "$FRAMEF" 2>/dev/null
    C=$((C + 1))
    echo "PUSH c=$C len=$LEN ch=1 pid=$PID addr=$B" >> "$PLOG" 2>/dev/null
    save_base
    echo "ok=1 pid=$PID addr=$B len=$LEN host=$HOST port=$PORT"
    exit 0
  fi
  echo "ok=0 reason=grab_failed bad=$LASTBAD pid=$PID base=$B"
  exit 0
fi

log "START v32 interval=$INTERVAL hb=$HB host=$HOST port=$PORT out=$OUT"
while :; do
  tick
  T0=$T
  if ! ensure_pid; then
    sleep_cs 500
    continue
  fi
  if ! load_base; then
    # 无 base.txt：先按缺省地址试，失败走重定位
    [ "$B" -le 0 ] && B=8460036
    if ! relocate; then
      log "NOBASE relocate_fail bad=$LASTBAD next=$((RL_AT - T))cs"
      tick
      sleep_cs $((IC - (T - T0)))
      continue
    fi
  elif [ -z "$BPID" ] || [ "$BPID" != "$PID" ]; then
    # ECluster 重启（PID 变化）或旧格式 base：先廉价校验，仍有效只补写 PID，避免无谓重定位
    if head_at "$B"; then
      save_base
      log "REBIND pid=$PID addr=$B"
    elif relocate; then
      log "RELOC ok addr=$B by=$LASTRELOC"
    else
      log "RELOC fail base=$B bad=$LASTBAD next=$((RL_AT - T))cs"
      tick
      sleep_cs $((IC - (T - T0)))
      continue
    fi
  elif ! head_at "$B"; then
    if relocate; then
      log "RELOC ok addr=$B by=$LASTRELOC"
    else
      log "RELOC fail base=$B bad=$LASTBAD next=$((RL_AT - T))cs"
      tick
      sleep_cs $((IC - (T - T0)))
      continue
    fi
  fi
  if grab_once_frame; then
    push_frame
    FAILN=0
  else
    FAILN=$((FAILN + 1))
    if [ $((FAILN % 20)) -eq 1 ]; then
      log "BAD addr=$B $LASTBAD"
    fi
    # 本帧不合格：不推新帧（live.jpg 与 DEBUG 保留上一帧合法内容）
    # 保活：连续失败每 HB 次重推上一帧，节奏与静态画面心跳一致，避免接收端断流
    if [ -s "$LIVE" ] && [ $((FAILN % HB)) -eq 0 ]; then
      nc -w "$NC_W" "$HOST" "$PORT" < "$LIVE" 2>/dev/null
      C=$((C + 1))
      echo "PUSH c=$C len=keep ch=0 pid=$PID addr=$B" >> "$PLOG" 2>/dev/null
    fi
    # 连续失败才触发一次退避重定位
    if [ $FAILN -ge 3 ]; then
      if relocate; then
        FAILN=0
        log "RELOC ok addr=$B by=$LASTRELOC"
      fi
    fi
  fi
  tick
  sleep_cs $((IC - (T - T0)))
done
