#!/system/bin/sh
# =============================================================================
# mmlink.sh — 小地图链路（mgrab v2.0 环形缓冲 + busybox httpd）唯一控制面  v2.3.0-beta35
# -----------------------------------------------------------------------------
# 存在理由：30510 通道只允许「单条短命令」，任何 for/while/grep 串联都会把
# 通道占满，表现为「点检测/清理后按钮卡死、后续动作全部超时」。
# 因此把所有复杂扫描、杀进程、删文件、拉起等待全部搬到仪表侧脚本内部，
# 车机 App 只下发 30 字节的 {c|k|w|u|d}，一次 RPC 完成一件事。
# beta35：进程枚举改为「一次 ps + awk」快照，不再逐个 /proc 读 cmdline（旧实现
#   80+ 进程 × tr 在负载下使 w/c 超过 12s RPC 超时，导致地图部署 wipe 假失败）。
#
# 用法（车机侧，全部 ≤40 字节）：
#   sh /data/local/tmp/mmlink.sh c   check  只读：脚本在位/语法/mgrab 进程/端口/历史残留
#   sh /data/local/tmp/mmlink.sh k   kill   只停进程：mgrab + httpd + 全部历史 mmhttp 进程
#   sh /data/local/tmp/mmlink.sh w   wipe   清场：停进程 → 删旧地图文件（部署前置）
#   sh /data/local/tmp/mmlink.sh u   up     拉起：已在本就返回 already，绝不重复下发
#   sh /data/local/tmp/mmlink.sh d   down   停止：等价 kill
#
# 口径红线：
#   1) 现役链路只有 mgrab.sh v2.0（/data/local/tmp/mgrab.sh + /data/local/tmp/mgrab/ 工作目录
#      + www/frame.jpg + busybox httpd 18080）。旧 mmhttp*/mmboot/mmconf 等历史链路只允许被
#      识别为残留并清除，不得再拉起。
#   2) 本脚本不写任何开机自启（init.rc / service.d / p7boot.sh / mmboot.sh 一律不碰），
#      不做后台看门狗，不会被别的进程反向拉起。
#   3) 输出统一单行 KV，便于 30510 单次回包解析。
# =============================================================================

MG_DIR=/data/local/tmp/mgrab
MG_WWW=$MG_DIR/www
MG_CUR=$MG_WWW/frame.jpg
MG_PID=$MG_DIR/mgrab.pid
MG_SH=/data/local/tmp/mgrab.sh
MG_LOG=$MG_DIR/mgrab.log
MG_PORT=18080

PROBE=/data/p7assist/probe
LOGD=/data/p7assist/log
TMPD=/data/local/tmp

# 历史链路的 pid 文件（部署时必须清掉，否则 stale pid 会让判活误报在跑）
OLD_PIDFS="$TMPD/mmhttp10/pid $TMPD/mmhttp10.pid /data/p7assist/tmp/mmhttp9.pid /data/p7assist/mmhttp9.pid"

# 历史链路的脚本/配置文件（部署前置必须删干净）
OLD_FILES="$PROBE/mmhttp5.sh $PROBE/mmhttp6.sh $PROBE/mmhttp7.sh $PROBE/mmhttp8.sh \
$PROBE/mmhttp9.sh $PROBE/mmhttp10.sh $PROBE/mmhttp11.sh $PROBE/mmhttp12.sh \
$PROBE/mmboot.sh $PROBE/mminstall.sh $PROBE/mmconf $PROBE/mmpurge.sh"

# 历史链路的日志与产物（会让新一轮部署读到旧帧/旧基线，必须一起清）
OLD_LOGS="$LOGD/base.txt $LOGD/live.jpg $LOGD/push.log $LOGD/mmgrab.out.log \
$LOGD/mmhttp5.log $LOGD/mmhttp5.stat $LOGD/mmboot.log $LOGD/mmboot.pid \
$LOGD/mm.out $LOGD/mm.stat $LOGD/mm_state $LOGD/mmhttp10.log $LOGD/mmpurge.log"

# 历史链路的目录残留（仅清这些旧目录，不动 /data/sr）
OLD_DIRS="$LOGD/www /tmp/mm_state $TMPD/mmhttp10 $TMPD/mmhttp9 $TMPD/mmhttp13 $TMPD/mmhttp14 $TMPD/mmhttp15"

# 历史链路进程特征（POSIX ERE，一次 ps 快照过滤；旧 mmhttp/httpd:9999 + 本轮之前的诊断态进程）
OLD_RE='mmhttp[0-9]+\.sh|mmboot\.sh|mminstall\.sh|mmpurge\.sh|mmframe\.sh|mmstream\.sh|httpd .*-p 9999|p7ring\.sh|p7diag\.sh|p7mon\.sh'

SELF=$$

# 一次 ps 快照；ps_pids 在快照文本上按 ERE 过滤输出 pid 列表
PS=""
snap_ps() { PS=$(ps 2>/dev/null); }
ps_pids() { printf '%s\n' "$PS" | awk -v re="$1" '$1 ~ /^[0-9]+$/ && $0 ~ re { print $1 }'; }

# mgrab serve/lo 主进程：优先 pid 文件（kill -0 验证），失效才查 ps 快照
mg_pid() {
    _p=$(cat "$MG_PID" 2>/dev/null)
    case "$_p" in ''|*[!0-9]*) _p="" ;; *) kill -0 "$_p" 2>/dev/null || _p="" ;; esac
    if [ -z "$_p" ]; then
        _p=$(ps_pids 'mgrab[.]sh (serve|lo)')
        _p=${_p%% *}
    fi
    printf '%s' "$_p"
}

# httpd 供帧进程：优先 pid 文件，失效才查 ps 快照
httpd_pid() {
    _p=$(cat "$MG_DIR/httpd.pid" 2>/dev/null)
    case "$_p" in ''|*[!0-9]*) _p="" ;; *) kill -0 "$_p" 2>/dev/null || _p="" ;; esac
    if [ -z "$_p" ]; then
        _p=$(ps_pids 'httpd .*-p 18080 .*mgrab/www')
        _p=${_p%% *}
    fi
    printf '%s' "$_p"
}

# 端口监听判定（/proc/net/tcp 状态 0A=LISTEN，端口十六进制）
port_of() {
    _hx=$(printf '%04X' "$1" 2>/dev/null)
    _hit=0
    for _f in /proc/net/tcp /proc/net/tcp6; do
        [ -f "$_f" ] || continue
        _ln=0
        while read -r _a _b _c2 _st _rest; do
            _ln=$((_ln + 1))
            [ "$_ln" -le 1 ] && continue
            case "$_st" in
            0A) case "$_b" in *":$_hx") _hit=1 ;; esac ;;
            esac
        done < "$_f"
        [ "$_hit" = "1" ] && break
    done
    printf '%s' "$_hit"
}

count_old() {
    [ -n "$PS" ] || snap_ps
    _n=$(ps_pids "$OLD_RE" | wc -l | tr -d ' \t')
    [ -n "$_n" ] || _n=0
    printf '%s' "$_n"
}

old_list() {
    [ -n "$PS" ] || snap_ps
    _l=$(printf '%s\n' "$PS" | awk -v re="$OLD_RE" '
        $1 ~ /^[0-9]+$/ && $0 ~ re {
            for (i = 4; i <= NF; i++) {
                if ($i ~ /\.sh$/ || $i ~ /httpd/) {
                    n = $i; sub(/^.*\//, "", n)
                    if (index("," L ",", "," n ",") == 0) L = (L == "" ? n : L "," n)
                    break
                }
            }
        } END { printf "%s", L }')
    [ -n "$_l" ] || _l=none
    printf '%s' "$_l"
}

file_list() {
    _l=""
    for _f in $OLD_FILES; do
        [ -f "$_f" ] && _l="${_l}${_f##*/},"
    done
    _l=${_l%,}
    [ -n "$_l" ] || _l=none
    printf '%s' "$_l"
}

count_files() {
    _n=0
    for _f in $OLD_FILES; do
        [ -f "$_f" ] && _n=$((_n + 1))
    done
    printf '%s' "$_n"
}

count_logs() {
    _n=0
    for _f in $OLD_LOGS; do
        [ -f "$_f" ] && _n=$((_n + 1))
    done
    for _d in $OLD_DIRS; do
        [ -d "$_d" ] && _n=$((_n + 1))
    done
    printf '%s' "$_n"
}

# 只杀历史链路进程（一次快照 + 一次复检，不做多轮 /proc 扫描）
kill_old() {
    snap_ps
    _pids=$(ps_pids "$OLD_RE")
    [ -z "$_pids" ] && return 0
    for _i in $_pids; do kill -KILL "$_i" 2>/dev/null; done
    sleep 0.15
    snap_ps
    _pids=$(ps_pids "$OLD_RE")
    for _i in $_pids; do kill -KILL "$_i" 2>/dev/null; done
    for _f in $OLD_PIDFS; do rm -f "$_f" 2>/dev/null; done
    return 0
}

kill_mg() {
    [ -n "$PS" ] || snap_ps
    _p=$(mg_pid)
    if [ -n "$_p" ]; then
        kill -KILL -"$_p" 2>/dev/null
        kill -KILL "$_p" 2>/dev/null
    fi
    _h=$(httpd_pid)
    if [ -n "$_h" ]; then
        kill -KILL "$_h" 2>/dev/null
    fi
    # 还有漏网的同特征进程则逐个补刀（同一快照内，毫秒级）
    for _i in $(ps_pids 'mgrab[.]sh (serve|lo)'); do
        [ "$_i" = "$SELF" ] && continue
        kill -KILL "$_i" 2>/dev/null
    done
    for _i in $(ps_pids 'httpd .*-p 18080 .*mgrab/www'); do
        kill -KILL "$_i" 2>/dev/null
    done
    rm -f "$MG_PID" "$MG_DIR/httpd.pid" 2>/dev/null
    sleep 0.1
}

do_check() {
    snap_ps
    _p=$(mg_pid)
    _mg=0
    [ -n "$_p" ] && _mg=1
    _sh=0
    [ -f "$MG_SH" ] && _sh=1
    _sy=0
    if [ "$_sh" = "1" ]; then sh -n "$MG_SH" 2>/dev/null && _sy=1; fi
    printf 'ok=1 mg=%s mgpid=%s port=%s sh=%s syn=%s old=%s files=%s logs=%s oldlist=%s filelist=%s\n' \
        "$_mg" "${_p:-0}" "$(port_of $MG_PORT)" "$_sh" "$_sy" \
        "$(count_old)" "$(count_files)" "$(count_logs)" "$(old_list)" "$(file_list)"
}

# 只读取证（单条短命令 t）：把 mgrab/httpd 内部卡点摊开，不改任何状态
do_tail() {
    _c=0; _a=-1; _cb=0; _ck=none; _st=0; _sq=none; _sl=0; _ne=DEAD; _lg=none
    if [ -f "$MG_CUR" ]; then
        _c=1
        _cb=$(wc -c < "$MG_CUR" 2>/dev/null | tr -d ' \t')
        [ -n "$_cb" ] || _cb=0
        _ck=$(md5sum "$MG_CUR" 2>/dev/null | cut -c1-8)
        if [ -z "$_ck" ]; then
            _ck=$(cksum "$MG_CUR" 2>/dev/null | cut -d' ' -f1)
        fi
        [ -n "$_ck" ] || _ck=none
        _n=$(date +%s 2>/dev/null)
        _m=$(stat -c %Y "$MG_CUR" 2>/dev/null)
        if [ -n "$_n" ] && [ -n "$_m" ]; then
            _a=$((_n - _m))
        fi
    fi
    if [ -f "$MG_DIR/state" ]; then
        _st=1
        read _sq _sl _sx _se < "$MG_DIR/state" 2>/dev/null
        [ -n "$_sq" ] || _sq=none
        [ -n "$_sl" ] || _sl=0
    fi
    _hp=$(cat "$MG_DIR/httpd.pid" 2>/dev/null)
    if [ -n "$_hp" ] && kill -0 "$_hp" 2>/dev/null; then
        _ne=OK
    elif [ -f "$MG_CUR" ] && [ "$(port_of $MG_PORT)" = "1" ]; then
        _ne=LISTEN
    fi
    _lg=$(tail -n 1 "$MG_LOG" 2>/dev/null | tr -d '\r' | tr -c 'a-zA-Z0-9:=._,/-' ' ' \
        | tr -s ' ' | cut -c1-70 | tr ' ' '_')
    [ -n "$_lg" ] || _lg=none
    printf 'ok=1 cur=%s age=%s cb=%s ck=%s st=%s seq=%s len=%s win=0 wb=0 ne=%s lg=%s\n' \
        "$_c" "$_a" "$_cb" "$_ck" "$_st" "$_sq" "$_sl" "$_ne" "$_lg"
}

# 部署对账（单条短命令 i）：回读脚本字节数/MD5/缺省端口/是否被环境变量覆盖
do_info() {
    _vb=0; _vm=none; _vp=none; _vc=ring; _ov=0
    if [ -f "$MG_SH" ]; then
        _vb=$(wc -c < "$MG_SH" 2>/dev/null | tr -d ' \t')
        [ -n "$_vb" ] || _vb=0
        _vm=$(md5sum "$MG_SH" 2>/dev/null | cut -c1-8)
        [ -n "$_vm" ] || _vm=none
        _vp=$(grep -m1 '^PORT=' "$MG_SH" 2>/dev/null | grep -o '[0-9][0-9]*' | head -n 1)
        [ -n "$_vp" ] || _vp=none
    fi
    _mp=$(mg_pid)
    if [ -n "$_mp" ] && [ -r "/proc/$_mp/environ" ]; then
        for _k in PORT INTERVAL MGRAB_DIR; do
            if tr '\0' '\n' < "/proc/$_mp/environ" 2>/dev/null | grep -q "^$_k="; then
                _ov=1
            fi
        done
    fi
    printf 'ok=1 vb=%s vm=%s vp=%s vc=%s ov=%s mp=%s ver=%s rver=%s\n' \
        "$_vb" "$_vm" "$_vp" "$_vc" "$_ov" "${_mp:-0}" \
        "$(_a=$(mg_ver); echo ${_a:-none})" "$(_a=$(cat "$MG_DIR/ver" 2>/dev/null | tr -dc 'a-zA-Z0-9._-'); echo ${_a:-none})"
}

do_kill() {
    snap_ps
    _o0=$(count_old)
    _m0=$(mg_pid)
    _h0=$(httpd_pid)
    kill_mg
    kill_old
    snap_ps
    _o=$(count_old)
    _p=$(mg_pid)
    _k=0
    [ "$_o0" -gt "$_o" ] 2>/dev/null && _k=$((_o0 - _o))
    [ -n "$_m0" ] && [ -z "$_p" ] && _k=$((_k + 1))
    [ -n "$_h0" ] && [ -z "$(httpd_pid)" ] && _k=$((_k + 1))
    printf 'ok=%s mg=%s mgpid=%s httpd=%s old=%s killed=%s oldlist=%s\n' \
        "$([ "$_o" = "0" ] && [ -z "$_p" ] && echo 1 || echo 0)" \
        "$([ -n "$_p" ] && echo 1 || echo 0)" "${_p:-0}" "$([ -n "$_h0" ] && echo 0 || echo 0)" \
        "$_o" "$_k" "$(old_list)"
}

do_wipe() {
    snap_ps
    kill_mg
    kill_old
    for _f in $OLD_FILES $OLD_LOGS $OLD_PIDFS; do
        rm -f "$_f" 2>/dev/null
    done
    rm -rf $OLD_DIRS 2>/dev/null
    # mgrab 工作目录只清「上一轮的帧/状态/日志」，脚本本体保留给 FTP 覆盖
    rm -f "$MG_CUR" "$MG_CUR.tmp" "$MG_WWW/.frame.new" "$MG_DIR/state" "$MG_DIR/win.bin" \
        "$MG_DIR/win.hex" "$MG_PID" "$MG_DIR/httpd.pid" "$MG_LOG" "$MG_DIR/httpd.log" \
        "$MG_DIR/ver" "$MG_DIR/boot.log" 2>/dev/null
    snap_ps
    _o=$(count_old)
    _f=$(count_files)
    _l=$(count_logs)
    printf 'ok=%s mg=0 old=%s files=%s logs=%s filelist=%s\n' \
        "$([ "$_o" = "0" ] && [ "$_f" = "0" ] && [ "$_l" = "0" ] && echo 1 || echo 0)" \
        "$_o" "$_f" "$_l" "$(file_list)"
}

# 脚本版本标记（mgrab.sh 第 2 行 `# VER=`）：用于「脚本换了、进程还是旧的」对账。
mg_ver() {
    grep -m1 '^# VER=' "$MG_SH" 2>/dev/null | cut -d= -f2 | tr -dc 'a-zA-Z0-9._-'
}

do_up() {
    snap_ps
    # 旧链路进程先清掉再谈拉起：mmhttp* 与 mgrab 抢写/占端口
    if [ "$(count_old)" != "0" ]; then
        kill_old >/dev/null 2>&1
        snap_ps
    fi
    _p=$(mg_pid)
    _sv=$(mg_ver)
    _rl=0
    if [ -n "$_p" ]; then
        # 换版检测：mgrab.sh 已被 FTP 覆盖成新版本，而 pid 指向的进程还是旧脚本起的，必须重启
        _rv=$(cat "$MG_DIR/ver" 2>/dev/null | tr -dc 'a-zA-Z0-9._-')
        if [ -n "$_sv" ] && [ "$_sv" != "$_rv" ]; then
            kill_mg
            _rl=1
            snap_ps
            _p=$(mg_pid)
        fi
    fi
    if [ -n "$_p" ]; then
        printf 'ok=1 state=already mg=1 mgpid=%s port=%s old=%s ver=%s\n' \
            "$_p" "$(port_of $MG_PORT)" "$(count_old)" "$(_a=$(mg_ver); echo ${_a:-none})"
        return 0
    fi
    if [ ! -f "$MG_SH" ]; then
        printf 'ok=0 state=miss mg=0 err=no_script\n'
        return 1
    fi
    if ! sh -n "$MG_SH" 2>/dev/null; then
        printf 'ok=0 state=bad mg=0 err=syntax\n'
        return 1
    fi
    mkdir -p "$MG_WWW" 2>/dev/null
    setsid sh "$MG_SH" serve >"$MG_LOG" 2>&1 </dev/null &
    _i=0
    while [ "$_i" -lt 20 ]; do
        sleep 0.1
        _p=$(mg_pid)
        if [ -n "$_p" ] && [ "$(port_of $MG_PORT)" = "1" ]; then break; fi
        _i=$((_i + 1))
    done
    if [ -n "$_p" ]; then
        printf 'ok=1 state=started mg=1 mgpid=%s port=%s old=%s reload=%s ver=%s\n' \
            "$_p" "$(port_of $MG_PORT)" "$(count_old)" "$_rl" "$(_a=$(mg_ver); echo ${_a:-none})"
        return 0
    fi
    printf 'ok=0 state=dead mg=0 err=no_pid log=%s\n' "$(tail -n 1 "$MG_LOG" 2>/dev/null | tr -d ' ' | tr -c 'a-zA-Z0-9:=._-' ' ' | cut -c1-60)"
    return 1
}

case "$1" in
c|check) do_check ;;
t|tail) do_tail ;;
i|info) do_info ;;
k|kill) do_kill ;;
w|wipe) do_wipe ;;
u|up) do_up ;;
d|down) do_kill ;;
*)
    printf 'ok=0 err=usage\n'
    printf 'usage: sh %s {c|k|w|u|d}\n' "$0"
    exit 2
    ;;
esac
