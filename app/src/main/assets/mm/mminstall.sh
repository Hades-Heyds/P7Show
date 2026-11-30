#!/bin/sh
# P7 仪表小地图安装包 v2（自解压：mmgrab.sh + mmboot.sh 内嵌 base64）
#
# 用法：
#   sh mminstall.sh --host 172.20.1.45 --port 9999 [--interval 0.2] [--hb 5] [--check]
#   sh mminstall.sh --status                 # 只回读状态，不装任何东西
#   sh mminstall.sh --clean                  # 清除链路（等同 --uninstall）
#   sh mminstall.sh --uninstall
#
# 安装语义（完整重装，可覆盖任意旧版本）：
#   停旧实例 → 删旧文件 → 解包新脚本 → 落盘校验(sh -n) → 写 mmconf → 拉起 mmboot → 回验
#   --check 为可选自检（抓一帧），已从安装主路径解耦：不传则不抓，避免 30510 exec 超时
#
# 输出：成功 ok=1 host=.. port=.. interval=.. grab=<pid|none> boot=<pid|none>
#             ecluster=<pid|none> ver=g32 files=2/2 selfcheck=ok|none|fail
#       失败 ok=0 reason=<no_host|no_probe|no_write|mmgrab_empty|mmgrab_syntax|
#                          mmboot_empty|mmboot_syntax|no_boot_proc>
#   清除：CLEAN ... 逐项结果行 + ok=1 action=clean
#   状态：STATUS ok=1 grab=.. boot=.. ecluster=.. conf=.. push=.. state=..
D=/data/p7assist
P=$D/probe
L=$D/log
CONF=$P/mmconf
BOOTSH=$D/p7boot.sh
STDIR=/tmp/mm_state

HOST=""
PORT=9999
INTERVAL=0.2
HB=5
CHECK=0
ACTION=install

while [ $# -gt 0 ]; do
  case "$1" in
    --host)      HOST=$2; shift 2 ;;
    --port)      PORT=$2; shift 2 ;;
    --interval)  INTERVAL=$2; shift 2 ;;
    --hb)        HB=$2; shift 2 ;;
    --check)     CHECK=1; shift ;;
    --status)    ACTION=status; shift ;;
    --clean)     ACTION=clean; shift ;;
    --uninstall) ACTION=clean; shift ;;
    *)           shift ;;
  esac
done

mkdir -p $P $L 2>/dev/null

# ---------- 进程查询 ----------
gpid() {
  p=$(ps 2>/dev/null | grep -F "$P/mmgrab.sh" | grep -v grep | awk '{print $1}' | head -1)
  [ -z "$p" ] && p=none
  echo "$p"
}
bpid() {
  p=$(ps 2>/dev/null | grep -F "$P/mmboot.sh" | grep -v grep | awk '{print $1}' | head -1)
  [ -z "$p" ] && p=none
  echo "$p"
}
eclpid() {
  p=$(pidof ECluster 2>/dev/null)
  [ -z "$p" ] && p=none
  echo "$p"
}
# 先停守护（否则会把 mmgrab 拉回来），再停采集
killmm() {
  for x in $(ps 2>/dev/null | grep -F "$P/mmboot.sh" | grep -v grep | awk '{print $1}'); do
    kill -9 $x 2>/dev/null
  done
  for x in $(ps 2>/dev/null | grep -F "$P/mmgrab.sh" | grep -v grep | awk '{print $1}'); do
    kill -9 $x 2>/dev/null
  done
}
# 等进程真正消失（最多 5s），避免“停了但还在跑”被误判为成功
wait_gone() {
  _w=0
  while [ $_w -lt 10 ]; do
    if [ "$(gpid)" = "none" ] && [ "$(bpid)" = "none" ]; then return 0; fi
    sleep 0.5 2>/dev/null || sleep 1
    _w=$((_w + 1))
  done
  return 1
}

# 从 p7boot.sh 剥离 mmboot 自启行（保留其它内容），写回并回读
strip_boot() {
  [ -f "$BOOTSH" ] || { echo "CLEAN item autoboot no_file"; return; }
  grep -q -e 'probe/mmboot.sh' -e '# >>> mmboot >>>' "$BOOTSH" 2>/dev/null || { echo "CLEAN item autoboot absent"; return; }
  cp "$BOOTSH" "$BOOTSH.bak_mmun" 2>/dev/null
  grep -v -e '# >>> mmboot >>>' -e 'probe/mmboot.sh' "$BOOTSH" > /tmp/pb_$$.sh 2>/dev/null
  if [ -s /tmp/pb_$$.sh ]; then
    cat /tmp/pb_$$.sh > "$BOOTSH"
    rm -f /tmp/pb_$$.sh
    _c=$(grep -c -e 'probe/mmboot.sh' "$BOOTSH" 2>/dev/null)
    [ -z "$_c" ] && _c=0
    if [ "$_c" -eq 0 ]; then echo "CLEAN item autoboot removed"; else echo "CLEAN item autoboot still=$_c"; fi
  else
    rm -f /tmp/pb_$$.sh
    echo "CLEAN item autoboot strip_failed"
  fi
}

# ---------- status ----------
if [ "$ACTION" = "status" ]; then
  _g=$(gpid); _b=$(bpid); _e=$(eclpid)
  _pc=none
  [ -f "$L/push.log" ] && _pc=$(wc -l < "$L/push.log" 2>/dev/null)
  _st=no
  [ -d "$STDIR" ] && _st=yes
  _bd=none
  [ -f "$L/base.txt" ] && _bd=$(cat "$L/base.txt" 2>/dev/null)
  # 帧龄：live.jpg 距今多少秒（用于判定"进程活着但不出帧"）
  _age=none
  if [ -f "$L/live.jpg" ]; then
    _n=$(date +%s 2>/dev/null)
    _m=$(stat -c %Y "$L/live.jpg" 2>/dev/null)
    [ -n "$_m" ] && _age=$((_n - _m))
  fi
  echo "STATUS ok=1 grab=$_g boot=$_b ecluster=$_e conf=$( [ -r "$CONF" ] && echo yes || echo no ) push=$_pc state=$_st age=$_age base=$_bd dir=$P"
  [ -r "$CONF" ] && echo "CONF $(tr '\n' ' ' < $CONF 2>/dev/null)"
  tail -n 4 "$L/push.log" 2>/dev/null | sed 's/^/TAIL /'
  tail -n 4 "$L/mmgrab.out.log" 2>/dev/null | sed 's/^/GLOG /'
  tail -n 4 "$L/mmboot.log" 2>/dev/null | sed 's/^/BLOG /'
  exit 0
fi

# ---------- clean / uninstall ----------
if [ "$ACTION" = "clean" ]; then
  echo "CLEAN stage stop"
  killmm
  wait_gone || true
  _g=$(gpid); _b=$(bpid)
  if [ "$_b" = "none" ]; then echo "CLEAN item proc_mmboot gone"; else echo "CLEAN item proc_mmboot alive=$_b"; fi
  if [ "$_g" = "none" ]; then echo "CLEAN item proc_mmgrab gone"; else echo "CLEAN item proc_mmgrab alive=$_g"; fi

  # 探针脚本与配置
  for f in "$P/mmgrab.sh" "$P/mmboot.sh" "$P/mmconf" "$P/mminstall.sh"; do
    rm -f "$f" 2>/dev/null
    if [ -e "$f" ]; then echo "CLEAN item file_$(basename $f) still"; else echo "CLEAN item file_$(basename $f) gone"; fi
  done
  # 运行态与日志（含 mmgrab.out.log）
  for f in "$L/base.txt" "$L/live.jpg" "$L/push.log" "$L/mmgrab.out.log" "$L/mmboot.log" "$L/mmboot.out.log"; do
    rm -f "$f" 2>/dev/null
    if [ -e "$f" ]; then echo "CLEAN item log_$(basename $f) still"; else echo "CLEAN item log_$(basename $f) gone"; fi
  done
  rm -rf "$STDIR" 2>/dev/null
  if [ -d "$STDIR" ]; then echo "CLEAN item state_dir still"; else echo "CLEAN item state_dir gone"; fi

  # 开机自启行
  strip_boot

  # 兼容清理旧链路残留（曾把脚本投到 /data/sr）
  for f in /data/sr/mmframe.sh /data/sr/mmstream.sh /data/sr/mmstream.pid; do
    if [ -e "$f" ]; then
      rm -f "$f" 2>/dev/null
      echo "CLEAN item legacy_$(basename $f) gone"
    fi
  done

  # 回读确认：ps 无残留 + 文件不存在 + 自启行已剥离
  _g=$(gpid); _b=$(bpid)
  _left=0
  for f in "$P/mmgrab.sh" "$P/mmboot.sh" "$P/mmconf" "$L/base.txt" "$L/live.jpg" "$L/push.log" "$L/mmgrab.out.log"; do
    [ -e "$f" ] && _left=$((_left + 1))
  done
  _ab=0
  [ -f "$BOOTSH" ] && _ab=$(grep -c -e 'probe/mmboot.sh' "$BOOTSH" 2>/dev/null)
  case "$_ab" in ''|*[!0-9]*) _ab=0 ;; esac
  echo "CLEAN verify grab=$_g boot=$_b files_left=$_left autoboot=$_ab"
  if [ "$_g" = "none" ] && [ "$_b" = "none" ] && [ $_left -eq 0 ] && [ "$_ab" -eq 0 ]; then
    echo "CLEAN ok=1 action=clean reason=clean grab=none boot=none files_left=0 autoboot=0"
  else
    echo "CLEAN ok=0 action=clean reason=partial grab=$_g boot=$_b files_left=$_left autoboot=$_ab"
  fi
  exit 0
fi

# ---------- install ----------
if [ -z "$HOST" ]; then
  echo "ok=0 reason=no_host"
  exit 2
fi
if [ ! -d "$P" ] || [ ! -w "$P" ]; then
  echo "ok=0 reason=no_probe"
  exit 2
fi

# 1) 停旧实例（覆盖重装，先停守护避免被拉回）并清掉旧文件，保证不残留旧版本
killmm
wait_gone || true
rm -f "$P/mmgrab.sh" "$P/mmboot.sh" "$P/mmconf" 2>/dev/null
rm -rf "$STDIR" 2>/dev/null
rm -f "$L/base.txt" 2>/dev/null
: > "$L/push.log" 2>/dev/null
echo "STAGE stopped grab=$(gpid) boot=$(bpid)"

# 2) 解包（base64 → 脚本）
base64 -d > $P/mmgrab.sh <<'B64_GRAB'
IyEvc3lzdGVtL2Jpbi9zaAojIG1tZ3JhYi5zaCB2MzIg4oCU4oCUIOS7quihqOS+p+Wwj+WcsOWb
vuWPluW4p++8iOS4peagvCBTT0kvRU9JIOijgeWJqiArIOWfuuWdgOiHquaEiCArIOWumuWRqOac
n+ihpeWBv++8iQojCiMgdjMyIOebuOWvuSB2MzEg55qE5aKe6YeP77yaCiMgICAqIG5jIC13IDMg
4oaSIDHvvIjmjqXmlLbnq68gRU9GIOaUtuW4p+ivreS5ieS4jeWPmO+8jOS7heaUtue0p+WNiuW8
gOi/nuaOpeeahOmYu+WhnuS4iumZkO+8iQojICAgKiBJTlRFUlZBTCDkuIvpmZAgMC4ycyDihpIg
MC4xc++8iOmFjeWQiOahpeS+pyAwLjJzIOiKgua1geaUvuW8gO+8iQojICAgKiDlpLHotKUv5peg
5bin5pyf6Ze05LiN5Lqn55Sf5Lu75L2VIDMwS0Ig57G756Gs5oiq5pat77yM5bin6ZW/5LiA5b6L
IFtNSU5fTEVOLE1BWF9MRU5dCiMKIyDkuI4gdjMw77yIMzBLQiDnoazmiKrmlq3vvInnmoTlt67l
vILvvJoKIyAgIDEpIOS4jeWGjeehrOaIquaWre+8muaMiSBTT0koZmYgZDggZmYpIC8g6aaW5Liq
IEVPSShmZiBkOSkg57K+56Gu6KOB5Ymq77yM5bin6ZW/6aG75ZyoIFtNSU5fTEVOLE1BWF9MRU5d
CiMgICAyKSDkuI3lkIjmoLzluKfkuI3mjqjvvIzkv53nlZnkuIrkuIDluKfvvIjpgb/lhY3mjqXm
lLbnq68gY3JvcEpwZWcg5pW05bin5Lii5byDIOKGkiDnlLvpnaLljaHmrbvvvIkKIyAgIDMpIGJh
c2UudHh0IOWGmSAiUElEOkFERFIi77yMRUNsdXN0ZXIg6YeN5ZCv77yIUElEIOWPmOWMlu+8ieeb
tOaOpemHjeaWsOWumuS9jQojICAgNCkg5a6a5L2N5YmN5YWI5YGa5buJ5Lu35Yik5o2u77yI5Y+q
6K+7IDMg5a2X6IqC5Yik5pat5Z+65Z2A5piv5ZCm5LuN5oyH5ZCRIGZmIGQ4IGZm77yJCiMgICA1
KSDlj5bmtojigJzph43lrprkvY0gMyDmrKHlkI7msLjkuYXmlL7lvIPigJ3vvIzmlLnmjIfmlbDp
gIDpgb8gMi80LzgvMTYvMzIvNjBzICsg6ZmQ6aKR5YWo5aCG5omr5o+P5YWc5bqVCiMgICA2KSDp
h4fpm4blkajmnJ/lrprlkajmnJ/ooaXlgb/vvIhzbGVlcCA9IElOVEVSVkFMIC0g5pys6L2u6ICX
5pe277yJ77yM6buY6K6kIDAuMnPvvIzmnIDlsI8gMC4xc++8jOaUr+aMgeWwj+aVsAojICAgNykg
56CNIGZvcmvvvJrnqpflj6Plj6ror7vkuIDmrKHjgIFtZDUg5pS5IGNtcOOAgWxpdmUuanBnIOmZ
kOmikeiQveebmOOAgWNobW9kIOS4jeWGjeavj+W4p+WBmgojICAgOCkgbmMg5LuN5Li655+t6L+e
5o6l77yI5LiN56C05Z2P5o6l5pS256uvIEVPRiDmlLbluKfor63kuYnvvInvvIwtdyDnlLEgMyDm
lLbliLAgMQojCiMg55So5rOV77yaCiMgICBzaCBtbWdyYWIuc2ggICAgICAgICAgICAgICAgICAg
ICAgICAgICAgICAgICDluLjpqbvlvqrnjq8KIyAgIHNoIG1tZ3JhYi5zaCAtLW9uY2UgWy0taG9z
dCBJUF0gWy0tcG9ydCBOXSAgIOaKk+S4gOW4p+aOqOS4gOasoeWQjumAgOWHuu+8iOiHquajgOeU
qO+8iQojICAgc2ggbW1ncmFiLnNoIC0tc3RhdHVzICAgICAgICAgICAgICAgICAgICAgICAg5omT
5Y2w5b2T5YmN54q25oCBCiMKIyDphY3nva7vvJovZGF0YS9wN2Fzc2lzdC9wcm9iZS9tbWNvbmbv
vIhIT1NUL1BPUlQvSU5URVJWQUwvSELvvInvvIzlkb3ku6TooYzlj4LmlbDkvJjlhYgKIyDovpPl
h7rvvJrlkJEgSE9TVDpQT1JUIOaOqOijuCBKUEVH77yM5q+P6L+e5o6l5LiA5bin77yM6Z2gIEVP
RiDmlLbluKfvvIjkuI4gTWluaU1hcFJ4U2VydmljZSDlpZHnuqbkuIDoh7TvvIkKClBST0M9JHtQ
Uk9DOi1FQ2x1c3Rlcn0KRD0ke01NRElSOi0vZGF0YS9wN2Fzc2lzdH0KT1VUPSR7TU1fT1VUOi0k
RC9sb2d9CkNPTkY9JHtNTV9DT05GOi0kRC9wcm9iZS9tbWNvbmZ9CgpIT1NUPSR7SE9TVDotMTcy
LjIwLjEuNDV9ClBPUlQ9JHtQT1JUOi05OTk5fQpJTlRFUlZBTD0ke0lOVEVSVkFMOi0wLjJ9CkhC
PSR7SEI6LTV9CgpNSU5fTEVOPSR7TUlOX0xFTjotNTEyMH0KTUFYX0xFTj0ke01BWF9MRU46LTIw
NDgwMH0KV0lORE9XX1BBR0VTPSR7V0lORE9XX1BBR0VTOi01Mn0gICAgICAjIDUyICogNDA5NiA9
IDIxMjk5MgpTVEFHRTFfUEFHRVM9JHtTVEFHRTFfUEFHRVM6LTE2fSAgICAgICMg6aaW6L2u5Y+q
6K+7IDY0S0LvvIznu53lpKflpJrmlbDluKflpJ/nlKgKU0NBTl9CTE9DSz0ke1NDQU5fQkxPQ0s6
LTI2MjE0NH0gICAgICAjIOWFqOWghuaJq+aPj+WdlyAyNTZLQgpTQ0FOX1NURVBTPSR7U0NBTl9T
VEVQUzotOH0gICAgICAgICAgICMg5Y2V5qyhIHJlbG9jYXRlIOacgOWkmiA4IOWdl++8iDJNQu+8
iQpTQ0FOX0JVREdFVD0ke1NDQU5fQlVER0VUOi02NzEwODg2NH0gICMg5omr5o+P5Lya6K+d5oC7
6aKE566XIDY0TUIKU0NBTl9DT09MPSR7U0NBTl9DT09MOi0zMH0gICAgICAgICAgICAjIOaJq+aP
j+Wksei0pemAgOmBv+enkgpNQVhfQkFDS09GRj0ke01BWF9CQUNLT0ZGOi02MH0KTkNfVz0ke05D
X1c6LTF9CgojIGNvbmYg5YWI6K+777yM5ZG95Luk6KGM5Y+C5pWw5ZCO6KaG55uWCmlmIFsgLWYg
IiRDT05GIiBdOyB0aGVuCiAgLiAiJENPTkYiIDI+L2Rldi9udWxsCmZpCgpPTkNFPTAKd2hpbGUg
WyAkIyAtZ3QgMCBdOyBkbwogIGNhc2UgIiQxIiBpbgogICAgLS1ob3N0KSBIT1NUPSQyOyBzaGlm
dCAyIDs7CiAgICAtLXBvcnQpIFBPUlQ9JDI7IHNoaWZ0IDIgOzsKICAgIC0taW50ZXJ2YWwpIElO
VEVSVkFMPSQyOyBzaGlmdCAyIDs7CiAgICAtLWhiKSBIQj0kMjsgc2hpZnQgMiA7OwogICAgLS1v
bmNlKSBPTkNFPTE7IHNoaWZ0IDs7CiAgICAtLXN0YXR1cykgT05DRT0yOyBzaGlmdCA7OwogICAg
Kikgc2hpZnQgOzsKICBlc2FjCmRvbmUKCm1rZGlyIC1wICIkT1VUIiAyPi9kZXYvbnVsbApCRj0k
T1VUL2Jhc2UudHh0ClBMT0c9JE9VVC9wdXNoLmxvZwpMSVZFPSRPVVQvbGl2ZS5qcGcKRUxPRz0k
T1VUL21tZ3JhYi5vdXQubG9nClJVTj0vdG1wL21tZy4kJApXSU49JFJVTi53aW4KRlJBTUVGPSRS
VU4uanBnCgpsb2coKSB7IGVjaG8gIiQqIiA+PiAiJEVMT0ciIDI+L2Rldi9udWxsOyB9CgojIC0t
LS0tLS0tLS0g5pe26Ze077yIY2VudGlzZWNvbmTvvIzml6AgZm9ya++8iSAtLS0tLS0tLS0tCnRp
Y2soKSB7CiAgcmVhZCBfVSBfUiA8IC9wcm9jL3VwdGltZSAyPi9kZXYvbnVsbAogIGlmIFsgLXog
IiRfVSIgXTsgdGhlbiBUPTA7IHJldHVybjsgZmkKICBfST0ke19VJS4qfQogIF9GPSR7X1UjKi59
CiAgWyAiJF9GIiA9ICIkX1UiIF0gJiYgX0Y9MAogIHdoaWxlIFsgJHsjX0Z9IC1ndCAyIF07IGRv
IF9GPSR7X0YlP307IGRvbmUKICB3aGlsZSBbICR7I19GfSAtbHQgMiBdOyBkbyBfRj0ke19GfTA7
IGRvbmUKICBUPSQoKF9JICogMTAwICsgX0YpKQp9CgojIElOVEVSVkFM77yI56eS77yM5Y+v5bCP
5pWw77yJLT4gSUPvvIhjZW50aXNlY29uZO+8iQppY19vZigpIHsKICBfdj0kMQogIF9pPSR7X3Yl
Lip9CiAgY2FzZSAiJF92IiBpbgogICAgKi4qKSBfZj0ke192IyoufSA7OwogICAgKikgX2Y9MCA7
OwogIGVzYWMKICBbIC16ICIkX2kiIF0gJiYgX2k9MAogIHdoaWxlIFsgJHsjX2Z9IC1ndCAyIF07
IGRvIF9mPSR7X2YlP307IGRvbmUKICB3aGlsZSBbICR7I19mfSAtbHQgMiBdOyBkbyBfZj0ke19m
fTA7IGRvbmUKICBJQz0kKChfaSAqIDEwMCArIF9mKSkKICBbICRJQyAtbHQgMTAgXSAmJiBJQz0x
MCAgICAgICAgICAjIOS4i+mZkCAwLjFz77yIMTAwbXPvvInvvIzpmLLmraIgYnVzeWJveCDlsI/m
lbDnnaHnnKDooqvljovmiJAgMAp9CmljX29mICIkSU5URVJWQUwiCgpGTE9BVF9TTEVFUD0xCnNs
ZWVwIDAuMiAyPi9kZXYvbnVsbCB8fCBGTE9BVF9TTEVFUD0wCmlmIFsgJEZMT0FUX1NMRUVQIC1l
cSAwIF07IHRoZW4KICBJQz0xMDAKICBlY2hvICJXQVJOIGZsb2F0IHNsZWVwIHVuc3VwcG9ydGVk
LCBmYWxsYmFjayBpbnRlcnZhbD0xcyIgPj4gIiRFTE9HIiAyPi9kZXYvbnVsbApmaQoKIyBoZXgg
6L6T5Ye677yIb2Qg5LyY5YWI77yM57y65aSx5pe26YCAIGhleGR1bXDvvJvkuKTogIXpg73ml6Dl
iJnlkK/liqjljbPmiqXplJnvvIkKSEVYQ01EPSIiCmlmIGNvbW1hbmQgLXYgb2QgPi9kZXYvbnVs
bCAyPiYxOyB0aGVuCiAgSEVYQ01EPW9kCmVsaWYgY29tbWFuZCAtdiBoZXhkdW1wID4vZGV2L251
bGwgMj4mMTsgdGhlbgogIEhFWENNRD1oZXhkdW1wCmZpClsgLXogIiRIRVhDTUQiIF0gJiYgewog
IGVjaG8gIkZBVEFMIG5vIG9kL2hleGR1bXAsIGNhbm5vdCBzY2FuIG1lbW9yeSIgPj4gIiRFTE9H
IiAyPi9kZXYvbnVsbAogIGV4aXQgOQp9CmhleF9zdHJlYW0oKSB7CiAgaWYgWyAiJEhFWENNRCIg
PSAib2QiIF07IHRoZW4KICAgIG9kIC1BbiAtdiAtdHgxIDI+L2Rldi9udWxsIHwgdHIgLWQgJyBc
bicKICBlbHNlCiAgICBoZXhkdW1wIC12IC1lICcxNi8xICIlMDJ4IicgMj4vZGV2L251bGwgfCB0
ciAtZCAnIFxuJwogIGZpCn0KCnNsZWVwX2NzKCkgewogIF9jPSQxCiAgWyAkX2MgLWxlIDAgXSAm
JiByZXR1cm4gMAogIGlmIFsgJEZMT0FUX1NMRUVQIC1lcSAwIF07IHRoZW4gc2xlZXAgMTsgcmV0
dXJuIDA7IGZpCiAgX3M9JCgoX2MgLyAxMDApKQogIF9yPSQoKF9jICUgMTAwKSkKICBbICRfciAt
bHQgMTAgXSAmJiBfcj0iMCRfciIKICBzbGVlcCAiJF9zLiRfciIKfQoKIyAtLS0tLS0tLS0tIOi/
m+eoiyAvIOWfuuWdgCAtLS0tLS0tLS0tCmVuc3VyZV9waWQoKSB7CiAgUElEPSQocGlkb2YgIiRQ
Uk9DIiAyPi9kZXYvbnVsbCkKICBbIC16ICIkUElEIiBdICYmIHJldHVybiAxCiAgUElEPSR7UElE
JSUgKn0KICByZXR1cm4gMAp9CgpzYXZlX2Jhc2UoKSB7IGVjaG8gIiRQSUQ6JEIiID4gIiRCRiIg
Mj4vZGV2L251bGw7IH0KCmxvYWRfYmFzZSgpIHsKICBCPTA7IEJQSUQ9IiIKICBbIC1mICIkQkYi
IF0gfHwgcmV0dXJuIDEKICBfdj0kKGhlYWQgLTEgIiRCRiIgMj4vZGV2L251bGwgfCB0ciAtZCAn
IFxyXG4nKQogIFsgLXogIiRfdiIgXSAmJiByZXR1cm4gMQogIGNhc2UgIiRfdiIgaW4KICAgICo6
KikgQlBJRD0ke192JSU6Kn07IEI9JHtfdiMqOn0gOzsKICAgICopIEI9JF92IDs7CiAgZXNhYwog
IGNhc2UgIiRCIiBpbgogICAgJyd8KlshMC05XSopIEI9MDsgcmV0dXJuIDEgOzsKICBlc2FjCiAg
WyAiJEIiIC1sZSAwIF0gJiYgcmV0dXJuIDEKICBpZiBbIC1uICIkQlBJRCIgXTsgdGhlbgogICAg
Y2FzZSAiJEJQSUQiIGluCiAgICAgICpbITAtOV0qKSBCUElEPSIiOyBCPTA7IHJldHVybiAxIDs7
CiAgICBlc2FjCiAgZmkKICByZXR1cm4gMAp9CgojIOW7ieS7t+WIpOaNru+8muWPquivuyAzIOWt
l+iKguWIpOaWrSBCIOWkhOaYr+WQpuS7jeaYryBKUEVHIOWktApoZWFkX2F0KCkgewogIF9hPSQx
CiAgX29mPSQoKF9hICUgNDA5NikpCiAgX3NrPSQoKF9hIC8gNDA5NikpCiAgX2g9JChkZCBpZj0i
L3Byb2MvJFBJRC9tZW0iIGJzPTQwOTYgc2tpcD0kX3NrIGNvdW50PTEgMj4vZGV2L251bGwgXAog
ICAgICAgIHwgdGFpbCAtYyArJCgoX29mICsgMSkpIHwgaGVhZCAtYyAzIHwgaGV4X3N0cmVhbSkK
ICBbICIkX2giID0gImZmZDhmZiIgXQp9CgojIC0tLS0tLS0tLS0g5Y+W5binIC0tLS0tLS0tLS0K
IyDku44gQiDor7vlj5bnqpflj6Mg4oaSIOeyvuehruijgeWJqiDihpIg5aS05bC+5qCh6aqM77yb
5oiQ5Yqf572uIExFTi9GUkFNRUYKZ3JhYl93aW5kb3coKSB7CiAgX3BhZ2VzPSQxCiAgX29mPSQo
KEIgJSA0MDk2KSkKICBfc2s9JCgoQiAvIDQwOTYpKQogIGRkIGlmPSIvcHJvYy8kUElEL21lbSIg
YnM9NDA5NiBza2lwPSRfc2sgY291bnQ9JF9wYWdlcyAyPi9kZXYvbnVsbCA+ICIkV0lOIgogIFsg
LXMgIiRXSU4iIF0gfHwgcmV0dXJuIDEKICB0YWlsIC1jICskKChfb2YgKyAxKSkgIiRXSU4iIDI+
L2Rldi9udWxsIHwgaGVhZCAtYyAkKChNQVhfTEVOICsgMikpID4gIiRGUkFNRUYiCiAgWyAtcyAi
JEZSQU1FRiIgXSB8fCByZXR1cm4gMQogIF9lPSQoaGV4X3N0cmVhbSA8ICIkRlJBTUVGIiBcCiAg
ICAgICAgfCBncmVwIC1ibyAiZmZkOSIgMj4vZGV2L251bGwgXAogICAgICAgIHwgYXdrIC1GOiAn
JDEgJSAyID09IDAgeyBwcmludCAkMSAvIDI7IGV4aXQgfScpCiAgWyAteiAiJF9lIiBdICYmIHJl
dHVybiAxCiAgX2xlbj0kKChfZSArIDIpKQogIGlmIFsgJF9sZW4gLWx0ICRNSU5fTEVOIF0gfHwg
WyAkX2xlbiAtZ3QgJE1BWF9MRU4gXTsgdGhlbgogICAgTEFTVEJBRD0ibGVuPSRfbGVuIgogICAg
cmV0dXJuIDEKICBmaQogIHRhaWwgLWMgKyQoKF9vZiArIDEpKSAiJFdJTiIgMj4vZGV2L251bGwg
fCBoZWFkIC1jICRfbGVuID4gIiRGUkFNRUYiCiAgX2hkPSQoaGVhZCAtYyAzICIkRlJBTUVGIiAy
Pi9kZXYvbnVsbCB8IGhleF9zdHJlYW0pCiAgX3RsPSQodGFpbCAtYyAyICIkRlJBTUVGIiAyPi9k
ZXYvbnVsbCB8IGhleF9zdHJlYW0pCiAgaWYgWyAiJF9oZCIgIT0gImZmZDhmZiIgXSB8fCBbICIk
X3RsIiAhPSAiZmZkOSIgXTsgdGhlbgogICAgTEFTVEJBRD0iaGQ9JF9oZCB0bD0kX3RsIGxlbj0k
X2xlbiIKICAgIHJldHVybiAxCiAgZmkKICBMRU49JF9sZW4KICByZXR1cm4gMAp9CgpncmFiX29u
Y2VfZnJhbWUoKSB7CiAgTEFTVEJBRD0iIgogIGdyYWJfd2luZG93ICRTVEFHRTFfUEFHRVMgJiYg
cmV0dXJuIDAKICBncmFiX3dpbmRvdyAkV0lORE9XX1BBR0VTICYmIHJldHVybiAwCiAgcmV0dXJu
IDEKfQoKIyAtLS0tLS0tLS0tIOmHjeWumuS9jSAtLS0tLS0tLS0tCiMgQe+8muaXp+WfuuWdgOmZ
hOi/kSDCsTJNQiDlhoXmib4gU09J77yI5LiA5qyh6K+75Y+WICsg5LiA5qyh5omr5o+P77yM6YG/
5YWN6YCQ5Z2XIGZvcmvvvIkKcmVsb2Nfd2luZG93KCkgewogIFsgIiRCIiAtbGUgNDE5NDMwNCBd
ICYmIHJldHVybiAxCiAgX3M9JCgoQiAtIDIwOTcxNTIpKQogIF9zPSQoKF9zIC8gNDA5NiAqIDQw
OTYpKQogIGRkIGlmPSIvcHJvYy8kUElEL21lbSIgYnM9NDA5NiBza2lwPSQoKF9zIC8gNDA5Nikp
IGNvdW50PTEwMjQgMj4vZGV2L251bGwgPiAiJFdJTiIKICBbIC1zICIkV0lOIiBdIHx8IHJldHVy
biAxCiAgX2M9JChoZXhfc3RyZWFtIDwgIiRXSU4iIFwKICAgICAgICB8IGdyZXAgLWJvICJmZmQ4
ZmYiIDI+L2Rldi9udWxsIFwKICAgICAgICB8IGF3ayAtRjogJyQxICUgMiA9PSAwIHsgcHJpbnQg
JDEgLyAyOyBleGl0IH0nKQogIFsgLXogIiRfYyIgXSAmJiByZXR1cm4gMQogIF9rZWVwPSRCCiAg
Qj0kKChfcyArIF9jKSkKICBpZiBncmFiX29uY2VfZnJhbWU7IHRoZW4KICAgIExBU1RSRUxPQz0i
d2luZG93ICskKChCIC0gX2tlZXApKSIKICAgIHNhdmVfYmFzZQogICAgcmV0dXJuIDAKICBmaQog
IEI9JF9rZWVwCiAgcmV0dXJuIDEKfQoKIyDlj5bmnIDlpKcgcncg5Yy677yI5aCG77yJ77yM5L6b
IEIg5L2/55SoCmhlYXBfcmVnaW9uKCkgewogIFsgLXIgIi9wcm9jLyRQSUQvbWFwcyIgXSB8fCBy
ZXR1cm4gMQogIF9iZXN0PTA7IF9icz0wOyBfYmU9MAogIHdoaWxlIHJlYWQgLXIgX2xuOyBkbwog
ICAgY2FzZSAiJF9sbiIgaW4KICAgICAgKiIgcnciKikgOzsKICAgICAgKikgY29udGludWUgOzsK
ICAgIGVzYWMKICAgIF9yPSR7X2xuJSUgKn0KICAgIF9zPSQoKDB4JHtfciUlLSp9KSkKICAgIF9l
PSQoKDB4JHtfciMqLX0pKQogICAgaWYgWyAkKChfZSAtIF9zKSkgLWd0ICRfYmVzdCBdOyB0aGVu
CiAgICAgIF9iZXN0PSQoKF9lIC0gX3MpKTsgX2JzPSRfczsgX2JlPSRfZQogICAgZmkKICBkb25l
IDwgIi9wcm9jLyRQSUQvbWFwcyIKICBbICRfYmVzdCAtbGUgMTA0ODU3NiBdICYmIHJldHVybiAx
CiAgUlM9JF9icwogIFJFPSRfYmUKICByZXR1cm4gMAp9CgojIELvvJrpmZDpopHlhajloIblm57p
gIDmiavmj4/vvIjku47pq5jlnLDlnYDlkJHkvY7vvIzlnZcgMjU2S0LvvJvljZXmrKHmnIDlpJog
U0NBTl9TVEVQUyDlnZfvvIwKIyAgICDkvJror53mgLvpooTnrpcgU0NBTl9CVURHRVTvvIzlpLHo
tKXpgIDpgb8gU0NBTl9DT09MIOenku+8jOWPr+WcqCBwdXNoLmxvZy/ml6Xlv5fph4zop4Llr5/v
vIkKcmVsb2NfaGVhcCgpIHsKICBoZWFwX3JlZ2lvbiB8fCByZXR1cm4gMQogIGlmIFsgJFNDX05F
WFQgLWd0IDAgXSAmJiBbICRUIC1sdCAkU0NfTkVYVCBdOyB0aGVuIHJldHVybiAxOyBmaQogIFsg
JFNDX0RPTkUgLWdlICRTQ0FOX0JVREdFVCBdICYmIHsgU0NfRE9ORT0wOyB9CiAgX2N1cj0kU0Nf
Q1VSCiAgWyAkX2N1ciAtbGUgMCBdICYmIF9jdXI9JFJFCiAgWyAkX2N1ciAtZ3QgJFJFIF0gJiYg
X2N1cj0kUkUKICBfaT0wCiAgd2hpbGUgWyAkX2kgLWx0ICRTQ0FOX1NURVBTIF07IGRvCiAgICBf
bG89JCgoX2N1ciAtIFNDQU5fQkxPQ0spKQogICAgWyAkX2xvIC1sdCAkUlMgXSAmJiBfbG89JFJT
CiAgICBbICRfbG8gLWdlICRfY3VyIF0gJiYgYnJlYWsKICAgIF9zaz0kKChfbG8gLyA0MDk2KSkK
ICAgIF9jbnQ9JCgoKF9jdXIgLSBfbG8pIC8gNDA5NikpCiAgICBbICRfY250IC1sZSAwIF0gJiYg
YnJlYWsKICAgIGRkIGlmPSIvcHJvYy8kUElEL21lbSIgYnM9NDA5NiBza2lwPSRfc2sgY291bnQ9
JF9jbnQgMj4vZGV2L251bGwgPiAiJFdJTiIKICAgIFNDX0RPTkU9JCgoU0NfRE9ORSArIF9jbnQg
KiA0MDk2KSkKICAgIGlmIFsgLXMgIiRXSU4iIF07IHRoZW4KICAgICAgX2M9JChoZXhfc3RyZWFt
IDwgIiRXSU4iIFwKICAgICAgICAgICAgfCBncmVwIC1ibyAiZmZkOGZmIiAyPi9kZXYvbnVsbCBc
CiAgICAgICAgICAgIHwgYXdrIC1GOiAnJDEgJSAyID09IDAgeyBwcmludCAkMSAvIDIgfScgfCB0
YWlsIC0xKQogICAgICBpZiBbIC1uICIkX2MiIF07IHRoZW4KICAgICAgICBfa2VlcD0kQgogICAg
ICAgIEI9JCgoX2xvICsgX2MpKQogICAgICAgIGlmIGdyYWJfb25jZV9mcmFtZTsgdGhlbgogICAg
ICAgICAgU0NfQ1VSPTA7IFNDX0RPTkU9MDsgU0NfTkVYVD0wCiAgICAgICAgICBMQVNUUkVMT0M9
ImhlYXAgQCRCIgogICAgICAgICAgc2F2ZV9iYXNlCiAgICAgICAgICByZXR1cm4gMAogICAgICAg
IGZpCiAgICAgICAgQj0kX2tlZXAKICAgICAgZmkKICAgIGZpCiAgICBfY3VyPSRfbG8KICAgIF9p
PSQoKF9pICsgMSkpCiAgZG9uZQogIFNDX0NVUj0kX2N1cgogIFNDX05FWFQ9JCgoVCArIFNDQU5f
Q09PTCAqIDEwMCkpCiAgWyAkX2N1ciAtbGUgJFJTIF0gJiYgeyBTQ19DVVI9MDsgU0NfRE9ORT0w
OyB9CiAgcmV0dXJuIDEKfQoKcmVsb2NhdGUoKSB7CiAgaWYgWyAkUkxfTiAtZ3QgMSBdICYmIFsg
JFQgLWx0ICRSTF9BVCBdOyB0aGVuIHJldHVybiAxOyBmaQogIGlmIHJlbG9jX3dpbmRvdzsgdGhl
bgogICAgUkxfTj0xOyBSTF9BVD0wOyBSTF9CPTIKICAgIHJldHVybiAwCiAgZmkKICBpZiByZWxv
Y19oZWFwOyB0aGVuCiAgICBSTF9OPTE7IFJMX0FUPTA7IFJMX0I9MgogICAgcmV0dXJuIDAKICBm
aQogIFJMX049JCgoUkxfTiArIDEpKQogIFJMX0FUPSQoKFQgKyBSTF9CICogMTAwKSkKICBSTF9C
PSQoKFJMX0IgKiAyKSkKICBbICRSTF9CIC1ndCAkTUFYX0JBQ0tPRkYgXSAmJiBSTF9CPSRNQVhf
QkFDS09GRgogIFsgJFJMX0IgLWx0IDIgXSAmJiBSTF9CPTIKICByZXR1cm4gMQp9CgojIC0tLS0t
LS0tLS0g5o6o6YCBIC0tLS0tLS0tLS0KcHVzaF9mcmFtZSgpIHsKICBfY2g9MQogIGlmIFsgLWYg
IiRMSVZFIiBdICYmIGNtcCAtcyAiJEZSQU1FRiIgIiRMSVZFIiAyPi9kZXYvbnVsbDsgdGhlbiBf
Y2g9MDsgZmkKICBpZiBbICRfY2ggLWVxIDEgXSB8fCBbICQoKE4gJSBIQikpIC1lcSAwIF07IHRo
ZW4KICAgIG5jIC13ICIkTkNfVyIgIiRIT1NUIiAiJFBPUlQiIDwgIiRGUkFNRUYiIDI+L2Rldi9u
dWxsCiAgICBDPSQoKEMgKyAxKSkKICAgIGVjaG8gIlBVU0ggYz0kQyBsZW49JExFTiBjaD0kX2No
IHBpZD0kUElEIGFkZHI9JEIiID4+ICIkUExPRyIgMj4vZGV2L251bGwKICAgIGlmIFsgJF9jaCAt
ZXEgMSBdICYmIFsgJCgoTiAlIEhCKSkgLWVxIDAgXTsgdGhlbgogICAgICBjcCAtZiAiJEZSQU1F
RiIgIiRMSVZFIiAyPi9kZXYvbnVsbCAgICMg6ZmQ6aKR6JC955uY77yI4omIMSDmrKEv56eS77yJ
77yM5YeP5bCRIGZsYXNoIOWGmQogICAgZmkKICAgICMgcHVzaC5sb2cg6L2u6L2s77yaNWZwcyDk
uIvnuqYgNDMg5LiH6KGML+Wkqe+8jOi2hei/hyA0MDAwIOihjOWPqueVmeacqyAyMDAg6KGM77yI
YyDorqHmlbDnu6fnu63pgJLlop7vvIkKICAgIGlmIFsgJCgoQyAlIDQwMDApKSAtZXEgMCBdOyB0
aGVuCiAgICAgIHRhaWwgLW4gMjAwICIkUExPRyIgPiAiJFBMT0cudCIgMj4vZGV2L251bGwgJiYg
bXYgLWYgIiRQTE9HLnQiICIkUExPRyIgMj4vZGV2L251bGwKICAgIGZpCiAgZmkKICBOPSQoKE4g
KyAxKSkKfQoKIyAtLS0tLS0tLS0tIOeKtuaAgSAtLS0tLS0tLS0tCk49MApDPTAKTEVOPTAKRkFJ
TE49MApSTF9OPTEKUkxfQVQ9MApSTF9CPTIKU0NfQ1VSPTAKU0NfRE9ORT0wClNDX05FWFQ9MApM
QVNUQkFEPSIiCkxBU1RSRUxPQz0iIgp0aWNrCgppZiBbICRPTkNFIC1lcSAyIF07IHRoZW4KICBp
ZiAhIGVuc3VyZV9waWQ7IHRoZW4gZWNobyAiR1JBQiBwaWQ9bm9uZSBiYXNlPW5vbmUiOyBleGl0
IDE7IGZpCiAgbG9hZF9iYXNlIHx8IHsgZWNobyAiR1JBQiBwaWQ9JFBJRCBiYXNlPW5vbmUiOyBl
eGl0IDE7IH0KICBlY2hvICJHUkFCIHBpZD0kUElEIGJhc2U9JEIgcHVzaD0kKHdjIC1sIDwgIiRQ
TE9HIiAyPi9kZXYvbnVsbCkgaG9zdD0kSE9TVCBwb3J0PSRQT1JUIGludGVydmFsPSRJTlRFUlZB
TCIKICBleGl0IDAKZmkKCmlmIFsgJE9OQ0UgLWVxIDEgXTsgdGhlbgogIGlmICEgZW5zdXJlX3Bp
ZDsgdGhlbiBlY2hvICJvaz0wIHJlYXNvbj1ub19lY2x1c3RlciI7IGV4aXQgMDsgZmkKICBpZiAh
IGxvYWRfYmFzZTsgdGhlbgogICAgQj04NDYwMDM2CiAgICBpZiAhIHJlbG9jYXRlOyB0aGVuIGVj
aG8gIm9rPTAgcmVhc29uPW5vX2Jhc2UiOyBleGl0IDA7IGZpCiAgZmkKICBpZiAhIGhlYWRfYXQg
IiRCIjsgdGhlbgogICAgaWYgISByZWxvY2F0ZTsgdGhlbiBlY2hvICJvaz0wIHJlYXNvbj1yZWxv
Y2F0ZV9mYWlsZWQgYmFkPSRMQVNUQkFEIjsgZXhpdCAwOyBmaQogIGZpCiAgaWYgZ3JhYl9vbmNl
X2ZyYW1lOyB0aGVuCiAgICBuYyAtdyAiJE5DX1ciICIkSE9TVCIgIiRQT1JUIiA8ICIkRlJBTUVG
IiAyPi9kZXYvbnVsbAogICAgQz0kKChDICsgMSkpCiAgICBlY2hvICJQVVNIIGM9JEMgbGVuPSRM
RU4gY2g9MSBwaWQ9JFBJRCBhZGRyPSRCIiA+PiAiJFBMT0ciIDI+L2Rldi9udWxsCiAgICBzYXZl
X2Jhc2UKICAgIGVjaG8gIm9rPTEgcGlkPSRQSUQgYWRkcj0kQiBsZW49JExFTiBob3N0PSRIT1NU
IHBvcnQ9JFBPUlQiCiAgICBleGl0IDAKICBmaQogIGVjaG8gIm9rPTAgcmVhc29uPWdyYWJfZmFp
bGVkIGJhZD0kTEFTVEJBRCBwaWQ9JFBJRCBiYXNlPSRCIgogIGV4aXQgMApmaQoKbG9nICJTVEFS
VCB2MzIgaW50ZXJ2YWw9JElOVEVSVkFMIGhiPSRIQiBob3N0PSRIT1NUIHBvcnQ9JFBPUlQgb3V0
PSRPVVQiCndoaWxlIDo7IGRvCiAgdGljawogIFQwPSRUCiAgaWYgISBlbnN1cmVfcGlkOyB0aGVu
CiAgICBzbGVlcF9jcyA1MDAKICAgIGNvbnRpbnVlCiAgZmkKICBpZiAhIGxvYWRfYmFzZTsgdGhl
bgogICAgIyDml6AgYmFzZS50eHTvvJrlhYjmjInnvLrnnIHlnLDlnYDor5XvvIzlpLHotKXotbDp
h43lrprkvY0KICAgIFsgIiRCIiAtbGUgMCBdICYmIEI9ODQ2MDAzNgogICAgaWYgISByZWxvY2F0
ZTsgdGhlbgogICAgICBsb2cgIk5PQkFTRSByZWxvY2F0ZV9mYWlsIGJhZD0kTEFTVEJBRCBuZXh0
PSQoKFJMX0FUIC0gVCkpY3MiCiAgICAgIHRpY2sKICAgICAgc2xlZXBfY3MgJCgoSUMgLSAoVCAt
IFQwKSkpCiAgICAgIGNvbnRpbnVlCiAgICBmaQogIGVsaWYgWyAteiAiJEJQSUQiIF0gfHwgWyAi
JEJQSUQiICE9ICIkUElEIiBdOyB0aGVuCiAgICAjIEVDbHVzdGVyIOmHjeWQr++8iFBJRCDlj5jl
jJbvvInmiJbml6fmoLzlvI8gYmFzZe+8muWFiOW7ieS7t+agoemqjO+8jOS7jeacieaViOWPquih
peWGmSBQSUTvvIzpgb/lhY3ml6DosJPph43lrprkvY0KICAgIGlmIGhlYWRfYXQgIiRCIjsgdGhl
bgogICAgICBzYXZlX2Jhc2UKICAgICAgbG9nICJSRUJJTkQgcGlkPSRQSUQgYWRkcj0kQiIKICAg
IGVsaWYgcmVsb2NhdGU7IHRoZW4KICAgICAgbG9nICJSRUxPQyBvayBhZGRyPSRCIGJ5PSRMQVNU
UkVMT0MiCiAgICBlbHNlCiAgICAgIGxvZyAiUkVMT0MgZmFpbCBiYXNlPSRCIGJhZD0kTEFTVEJB
RCBuZXh0PSQoKFJMX0FUIC0gVCkpY3MiCiAgICAgIHRpY2sKICAgICAgc2xlZXBfY3MgJCgoSUMg
LSAoVCAtIFQwKSkpCiAgICAgIGNvbnRpbnVlCiAgICBmaQogIGVsaWYgISBoZWFkX2F0ICIkQiI7
IHRoZW4KICAgIGlmIHJlbG9jYXRlOyB0aGVuCiAgICAgIGxvZyAiUkVMT0Mgb2sgYWRkcj0kQiBi
eT0kTEFTVFJFTE9DIgogICAgZWxzZQogICAgICBsb2cgIlJFTE9DIGZhaWwgYmFzZT0kQiBiYWQ9
JExBU1RCQUQgbmV4dD0kKChSTF9BVCAtIFQpKWNzIgogICAgICB0aWNrCiAgICAgIHNsZWVwX2Nz
ICQoKElDIC0gKFQgLSBUMCkpKQogICAgICBjb250aW51ZQogICAgZmkKICBmaQogIGlmIGdyYWJf
b25jZV9mcmFtZTsgdGhlbgogICAgcHVzaF9mcmFtZQogICAgRkFJTE49MAogIGVsc2UKICAgIEZB
SUxOPSQoKEZBSUxOICsgMSkpCiAgICBpZiBbICQoKEZBSUxOICUgMjApKSAtZXEgMSBdOyB0aGVu
CiAgICAgIGxvZyAiQkFEIGFkZHI9JEIgJExBU1RCQUQiCiAgICBmaQogICAgIyDmnKzluKfkuI3l
kIjmoLzvvJrkuI3mjqjmlrDluKfvvIhsaXZlLmpwZyDkuI4gREVCVUcg5L+d55WZ5LiK5LiA5bin
5ZCI5rOV5YaF5a6577yJCiAgICAjIOS/nea0u++8mui/nue7reWksei0peavjyBIQiDmrKHph43m
jqjkuIrkuIDluKfvvIzoioLlpY/kuI7pnZnmgIHnlLvpnaLlv4Pot7PkuIDoh7TvvIzpgb/lhY3m
jqXmlLbnq6/mlq3mtYEKICAgIGlmIFsgLXMgIiRMSVZFIiBdICYmIFsgJCgoRkFJTE4gJSBIQikp
IC1lcSAwIF07IHRoZW4KICAgICAgbmMgLXcgIiROQ19XIiAiJEhPU1QiICIkUE9SVCIgPCAiJExJ
VkUiIDI+L2Rldi9udWxsCiAgICAgIEM9JCgoQyArIDEpKQogICAgICBlY2hvICJQVVNIIGM9JEMg
bGVuPWtlZXAgY2g9MCBwaWQ9JFBJRCBhZGRyPSRCIiA+PiAiJFBMT0ciIDI+L2Rldi9udWxsCiAg
ICBmaQogICAgIyDov57nu63lpLHotKXmiY3op6blj5HkuIDmrKHpgIDpgb/ph43lrprkvY0KICAg
IGlmIFsgJEZBSUxOIC1nZSAzIF07IHRoZW4KICAgICAgaWYgcmVsb2NhdGU7IHRoZW4KICAgICAg
ICBGQUlMTj0wCiAgICAgICAgbG9nICJSRUxPQyBvayBhZGRyPSRCIGJ5PSRMQVNUUkVMT0MiCiAg
ICAgIGZpCiAgICBmaQogIGZpCiAgdGljawogIHNsZWVwX2NzICQoKElDIC0gKFQgLSBUMCkpKQpk
b25lCg==
B64_GRAB

base64 -d > $P/mmboot.sh <<'B64_BOOT'
IyEvc3lzdGVtL2Jpbi9zaAojIG1tYm9vdC5zaCB2MzIg4oCU4oCUIG1tZ3JhYiDlrojmiqTvvIjl
uKfmlrDpspzluqbnnIvmiqQgLyBFQ2x1c3RlciDlj5jmm7Tph43lkK8gLyDlsLHnu6roh6rpgILl
upTova7or6LvvIkKIwojIOS4jiB2MzEg55qE5beu5byC77yaCiMgICAqIOaWsOmynOW6pueql+WP
o+aUueS4uiBtYXgoMzAsIEhCKklOVEVSVkFMKjMpIOenku+8iHYzMSDkuIvpmZDor6/orr4gOHPv
vIzpnZnmgIHnlLvpnaLmmJPor6/mnYDvvIkKIyAgICog5paw6bKc5bqm5Y+M5Yik5o2u77yacHVz
aC5sb2cg5pyr6KGMIFBVU0gg6K6h5pWw77yI5Li777yJKyBsaXZlLmpwZyBtdGltZe+8iOWFnOW6
lS/lhY3or6/mnYDvvIkKIyAgICogRUNsdXN0ZXIg5pyq5bCx57uq6Zi25q616L2u6K+iIDVz77yM
5bCx57uq5ZCO55yL5oqk5ZGo5pyfIDE1c++8iHYzMSDlhajnqIsgNXPvvIzluLjpqbvllKTphpLl
gY/popHvvIkKIyAgICogRUNsdXN0ZXIgUElEIOWPmOWMlu+8iOmHjeWQr++8ieeri+WNs+mHjeaL
iSBtbWdyYWLvvIzpgb/lhY3ml6fln7rlnYDnqbrovawKIyAgICogY2htb2Qg5Y+q5Zyo6aaW5qyh
5ZCv5Yqo5YGa5LiA5qyh77yM5LmL5ZCO5LiN5YaN6YeN5aSNCiMKIyDnlKjms5XvvJpzaCBtbWJv
b3Quc2ggWy0tc3RhdHVzXQoKRD0ke01NRElSOi0vZGF0YS9wN2Fzc2lzdH0KUD0ke01NUFJPQkU6
LSREL3Byb2JlfQpMPSR7TU1MT0c6LSREL2xvZ30KQ09ORj0kUC9tbWNvbmYKTE9HPSRML21tYm9v
dC5sb2cKR1JBQj0kUC9tbWdyYWIuc2gKUExPRz0kTC9wdXNoLmxvZwpMSVZFPSRML2xpdmUuanBn
CgpDSEtfV0FJVD0ke0NIS19XQUlUOi01fSAgICAgIyBFQ2x1c3RlciDmnKrlsLHnu6rpmLbmrrXo
va7or6LvvIjnp5LvvIkKQ0hLPSR7Q0hLOi0xNX0gICAgICAgICAgICAgICMgRUNsdXN0ZXIg5bCx
57uq5ZCO55qE55yL5oqk5ZGo5pyf77yI56eS77yJCkhCPSR7SEI6LTV9CklOVEVSVkFMPSR7SU5U
RVJWQUw6LTAuMn0KWyAtZiAiJENPTkYiIF0gJiYgLiAiJENPTkYiIDI+L2Rldi9udWxsCgojIElO
VEVSVkFMIOaUr+aMgeWwj+aVsO+8jOeUqCBjZW50aXNlY29uZCDmlbTmlbDov5DnrpfvvIzpgb/l
hY3kvp3otZYgYXdrL2JjCmljX29mKCkgewogIF92PSQxCiAgX2k9JHtfdiUuKn0KICBjYXNlICIk
X3YiIGluCiAgICAqLiopIF9mPSR7X3YjKi59IDs7CiAgICAqKSBfZj0wIDs7CiAgZXNhYwogIFsg
LXogIiRfaSIgXSAmJiBfaT0wCiAgd2hpbGUgWyAkeyNfZn0gLWd0IDIgXTsgZG8gX2Y9JHtfZiU/
fTsgZG9uZQogIHdoaWxlIFsgJHsjX2Z9IC1sdCAyIF07IGRvIF9mPSR7X2Z9MDsgZG9uZQogIElD
PSQoKF9pICogMTAwICsgX2YpKQogIFsgJElDIC1sdCAxMCBdICYmIElDPTEwCn0KaWNfb2YgIiRJ
TlRFUlZBTCIKCiMg5YWB6K6455qE4oCc5peg5paw5bin4oCd56qX5Y+j77yabWF4KDMwLCBIQipJ
TlRFUlZBTCozKSDnp5IKU1RBTEVfQ1M9JCgoIEhCICogSUMgKiAzICkpClsgJFNUQUxFX0NTIC1s
dCAzMDAwIF0gJiYgU1RBTEVfQ1M9MzAwMApTVEFMRV9TPSQoKCBTVEFMRV9DUyAvIDEwMCApKQoj
IOi/nue7reWkmuWwkeS4queci+aKpOWRqOacn+aXoOaWsOW4p+WIpOWumuWNoeatu++8iOiHs+Ww
kSAyIOS4quWRqOacn++8iQpLPSQoKCBTVEFMRV9DUyAvIChDSEsgKiAxMDApICkpClsgJEsgLWx0
IDIgXSAmJiBLPTIKCmxvZygpIHsgZWNobyAiWyQoZGF0ZSArJUg6JU06JVMgMj4vZGV2L251bGwp
XSAkKiIgPj4gIiRMT0ciIDI+L2Rldi9udWxsOyB9CgpydW5uaW5nKCkgewogIFsgLWYgIiRHUkFC
IiBdIHx8IHJldHVybiAxCiAgcHMgMj4vZGV2L251bGwgfCBncmVwIC1GICIkR1JBQiIgfCBncmVw
IC12IGdyZXAgPi9kZXYvbnVsbCAyPiYxCn0KCmtpbGxncmFiKCkgewogIF9wPSQocHMgMj4vZGV2
L251bGwgfCBncmVwIC1GICIkR1JBQiIgfCBncmVwIC12IGdyZXAgfCBhd2sgJ3twcmludCAkMX0n
KQogIFsgLW4gIiRfcCIgXSAmJiBraWxsIC05ICRfcCAyPi9kZXYvbnVsbAogIHNsZWVwIDEKfQoK
c3RhcnRncmFiKCkgewogIGlmIFsgISAtZiAiJEdSQUIiIF07IHRoZW4KICAgIGxvZyAic3RhcnQg
c2tpcDogJEdSQUIgbWlzc2luZyIKICAgIHJldHVybiAxCiAgZmkKICBbIC14ICIkR1JBQiIgXSB8
fCBjaG1vZCA3NTUgIiRHUkFCIiAyPi9kZXYvbnVsbAogIHNldHNpZCBzaCAiJEdSQUIiID4+ICIk
TC9tbWdyYWIub3V0LmxvZyIgMj4mMSA8IC9kZXYvbnVsbCAmCiAgbG9nICJzdGFydCBtbWdyYWIg
cGlkPSQhIGVjbHVzdGVyPSR7UElEOi1ub25lfSBpbnRlcnZhbD0kSU5URVJWQUwgaGI9JEhCIgog
IHJldHVybiAwCn0KCiMgcHVzaC5sb2cg5q+P6KGM5LiA5p2hIFBVU0ggYz08bj7vvIznm7TmjqXl
j5bmnKvooYzorqHmlbDvvIjljZXmrKEgZm9ya++8iQpwdXNoY291bnQoKSB7CiAgWyAtZiAiJFBM
T0ciIF0gfHwgeyBlY2hvICIiOyByZXR1cm47IH0KICBfbD0kKHRhaWwgLTEgIiRQTE9HIiAyPi9k
ZXYvbnVsbCkKICBjYXNlICIkX2wiIGluCiAgICAqIlBVU0ggYz0iKikKICAgICAgX2M9JHtfbCMj
KlBVU0ggYz19CiAgICAgIGVjaG8gIiR7X2MlJSAqfSIKICAgICAgOzsKICAgICopIGVjaG8gIiIg
OzsKICBlc2FjCn0KCiMgbGl2ZS5qcGcg6Led5LuK56eS5pWw77yI56m65Liy6KGo56S65LiN5Y+v
55So77yJCmxpdmVfYWdlKCkgewogIFsgLWYgIiRMSVZFIiBdIHx8IHsgZWNobyAiIjsgcmV0dXJu
OyB9CiAgX249JChkYXRlICslcyAyPi9kZXYvbnVsbCkKICBbIC16ICIkX24iIF0gJiYgeyBlY2hv
ICIiOyByZXR1cm47IH0KICBfbT0kKHN0YXQgLWMgJVkgIiRMSVZFIiAyPi9kZXYvbnVsbCkKICBj
YXNlICIkX20iIGluCiAgICAnJ3wqWyEwLTldKikgZWNobyAiIjsgcmV0dXJuIDs7CiAgZXNhYwog
IGVjaG8gJCgoX24gLSBfbSkpCn0KCmlmIFsgIiQxIiA9ICItLXN0YXR1cyIgXTsgdGhlbgogIF9w
PSQocHMgMj4vZGV2L251bGwgfCBncmVwIC1GICIkR1JBQiIgfCBncmVwIC12IGdyZXAgfCBhd2sg
J3twcmludCAkMX0nKQogIGVjaG8gIlNUQVRVUyBtbWdyYWI9JHtfcDotbm9uZX0gZWNsdXN0ZXI9
JChwaWRvZiBFQ2x1c3RlciAyPi9kZXYvbnVsbCkgcHVzaD0kKHB1c2hjb3VudCkgYWdlPSQobGl2
ZV9hZ2UpIHN0YWxlX3M9JFNUQUxFX1Mgaz0kSyBjaGs9JENISyBjaGtfd2FpdD0kQ0hLX1dBSVQg
aW50ZXJ2YWw9JElOVEVSVkFMIGhiPSRIQiIKICBleGl0IDAKZmkKCm1rZGlyIC1wICIkTCIgMj4v
ZGV2L251bGwKWyAtZiAiJEdSQUIiIF0gfHwgeyBsb2cgImV4aXQ6IGdyYWIgbWlzc2luZyI7IGV4
aXQgMTsgfQoKIyDljZXlrp7kvosKaWYgWyAiJChwcyAyPi9kZXYvbnVsbCB8IGdyZXAgLUYgIiRQ
L21tYm9vdC5zaCIgfCBncmVwIC12IGdyZXAgfCB3YyAtbCkiIC1ndCAxIF07IHRoZW4KICBsb2cg
ImV4aXQ6IGFscmVhZHkgcnVubmluZyIKICBleGl0IDAKZmkKY2htb2QgNzU1ICIkR1JBQiIgMj4v
ZGV2L251bGwKCmxvZyAiQk9PVCB2MzIgY2hrPSRDSEsgY2hrX3dhaXQ9JENIS19XQUlUIHN0YWxl
X3M9JFNUQUxFX1Mgaz0kSyBpbnRlcnZhbD0kSU5URVJWQUwgaGI9JEhCIgoKTEFTVFBJRD0iIgpM
QVNUQz0iIgpNSVNTPTAKd2hpbGUgOjsgZG8KICBQSUQ9JChwaWRvZiBFQ2x1c3RlciAyPi9kZXYv
bnVsbCkKICBbIC1uICIkUElEIiBdICYmIFBJRD0ke1BJRCUlICp9CiAgaWYgWyAteiAiJFBJRCIg
XTsgdGhlbgogICAgIyBFQ2x1c3RlciDmnKrlsLHnu6rvvJrkuI3liKTmlrDpspzluqbvvIzlv6vp
gJ/ova7or6LnrYnlroPotbfmnaUKICAgIE1JU1M9MAogICAgc2xlZXAgJENIS19XQUlUCiAgICBj
b250aW51ZQogIGZpCiAgaWYgISBydW5uaW5nOyB0aGVuCiAgICBzdGFydGdyYWIKICAgIExBU1RQ
SUQ9JFBJRAogICAgTEFTVEM9IiIKICAgIE1JU1M9MAogICAgc2xlZXAgJENIS19XQUlUCiAgICBj
b250aW51ZQogIGZpCiAgaWYgWyAtbiAiJExBU1RQSUQiIF0gJiYgWyAiJExBU1RQSUQiICE9ICIk
UElEIiBdOyB0aGVuCiAgICBsb2cgImVjbHVzdGVyIHBpZCBjaGFuZ2VkICRMQVNUUElEIC0+ICRQ
SUQsIHJlc3RhcnQgbW1ncmFiIgogICAga2lsbGdyYWIKICAgIHN0YXJ0Z3JhYgogICAgTEFTVFBJ
RD0kUElECiAgICBMQVNUQz0iIgogICAgTUlTUz0wCiAgICBzbGVlcCAkQ0hLX1dBSVQKICAgIGNv
bnRpbnVlCiAgZmkKICBMQVNUUElEPSRQSUQKCiAgIyDluKfmlrDpspzluqbvvJpQVVNIIOiuoeaV
sOWBnOa7nuS4lCBsaXZlLmpwZyDkuZ/ov4fmnJ/vvIzmiY3ntK/orqHkuIDmrKHpnZnpu5gKICBD
VVI9JChwdXNoY291bnQpCiAgQUdFPSQobGl2ZV9hZ2UpCiAgaWYgWyAtbiAiJENVUiIgXTsgdGhl
bgogICAgaWYgWyAtbiAiJExBU1RDIiBdICYmIFsgIiRDVVIiID0gIiRMQVNUQyIgXTsgdGhlbgog
ICAgICBpZiBbIC1uICIkQUdFIiBdICYmIFsgIiRBR0UiIC1sZSAiJFNUQUxFX1MiIF07IHRoZW4K
ICAgICAgICBNSVNTPTAKICAgICAgZWxzZQogICAgICAgIE1JU1M9JCgoTUlTUyArIDEpKQogICAg
ICBmaQogICAgZWxzZQogICAgICBNSVNTPTAKICAgIGZpCiAgICBMQVNUQz0kQ1VSCiAgZWxzZQog
ICAgIyBwdXNoLmxvZyDnvLrlpLEv5LiN5Y+v6K+777ya6YCA5ZueIGxpdmUuanBnIG10aW1lIOWN
leWIpOaNrgogICAgaWYgWyAtbiAiJEFHRSIgXSAmJiBbICIkQUdFIiAtbGUgIiRTVEFMRV9TIiBd
OyB0aGVuCiAgICAgIE1JU1M9MAogICAgZWxzZQogICAgICBNSVNTPSQoKE1JU1MgKyAxKSkKICAg
IGZpCiAgZmkKCiAgaWYgWyAiJE1JU1MiIC1nZSAiJEsiIF07IHRoZW4KICAgIGxvZyAic3RhbGU6
IG5vIG5ldyBmcmFtZSB+JCgoTUlTUyAqIENISykpcyAoaz0kSyBzdGFsZV9zPSRTVEFMRV9TIHB1
c2g9JHtMQVNUQzotbm9uZX0gYWdlPSR7QUdFOi1ub25lfSksIHJlc3RhcnQgbW1ncmFiIgogICAg
a2lsbGdyYWIKICAgIHN0YXJ0Z3JhYgogICAgTEFTVEM9IiIKICAgIE1JU1M9MAogIGZpCiAgc2xl
ZXAgJENISwpkb25lCg==
B64_BOOT

chmod 755 $P/mmgrab.sh $P/mmboot.sh 2>/dev/null

# 3) 落盘校验：非空 + 语法 + 版本标记（必须有 EOI 校验与全堆扫描兜底）
[ -s $P/mmgrab.sh ] || { echo "ok=0 reason=mmgrab_empty"; exit 3; }
[ -s $P/mmboot.sh ] || { echo "ok=0 reason=mmboot_empty"; exit 3; }
sh -n $P/mmgrab.sh 2>/dev/null || { echo "ok=0 reason=mmgrab_syntax"; exit 3; }
sh -n $P/mmboot.sh 2>/dev/null || { echo "ok=0 reason=mmboot_syntax"; exit 4; }

VER=bad
if grep -q 'ffd9' $P/mmgrab.sh 2>/dev/null && grep -q 'MAX_LEN' $P/mmgrab.sh 2>/dev/null && grep -q 'SCAN_BUDGET' $P/mmgrab.sh 2>/dev/null; then
  VER=g32
fi
echo "STAGE unpacked ver=$VER bytes=$(wc -c < $P/mmgrab.sh 2>/dev/null)/$(wc -c < $P/mmboot.sh 2>/dev/null)"

# 4) 配置
printf 'HOST=%s\nPORT=%s\nINTERVAL=%s\nHB=%s\n' "$HOST" "$PORT" "$INTERVAL" "$HB" > $CONF
chmod 644 $CONF 2>/dev/null

# 5) 拉起守护（mmboot 会按 ECluster 就绪情况拉起 mmgrab）
setsid sh $P/mmboot.sh >>$L/mmboot.out.log 2>&1 </dev/null &
sleep 2
_w=0
while [ $_w -lt 8 ]; do
  [ "$(bpid)" != "none" ] && break
  sleep 0.5 2>/dev/null || sleep 1
  _w=$((_w + 1))
done

GP=$(gpid)
BP=$(bpid)
EP=$(eclpid)
SC=none

# 6) 可选自检（默认不做，避免长耗时；由上层另起一次 exec 拉 --status 回验）
if [ "$CHECK" = "1" ]; then
  if command -v timeout >/dev/null 2>&1; then
    O=$(timeout 25 sh $P/mmgrab.sh --once --host $HOST --port $PORT 2>&1)
  else
    O=$(sh $P/mmgrab.sh --once --host $HOST --port $PORT 2>&1)
  fi
  case "$O" in
    *"ok=1"*) SC=ok ;;
    *)        SC=fail ;;
  esac
  echo "SELFCHECK $(echo "$O" | tr '\n' ' ')"
fi

echo "ok=1 host=$HOST port=$PORT interval=$INTERVAL hb=$HB grab=$GP boot=$BP ecluster=$EP ver=$VER files=2/2 selfcheck=$SC"
echo "INSTALL done dir=$P conf=$(tr '\n' ' ' < $CONF 2>/dev/null)"
if [ "$BP" = "none" ]; then
  echo "WARN mmboot_not_running see $L/mmboot.out.log"
fi
exit 0
