#!/system/bin/sh
# =============================================================================
# mmlink.sh — 小地图链路（mgrab）唯一控制面  v2.2.25-beta66
# -----------------------------------------------------------------------------
# 存在理由：30510 通道只允许「单条短命令」，任何 for/while/grep 串联都会把
# 通道占满，表现为「点检测/清理后按钮卡死、后续动作全部超时」。
# 因此把所有复杂扫描、杀进程、删文件、拉起等待全部搬到仪表侧脚本内部，
# 车机 App 只下发 30 字节的 {c|k|w|u|d}，一次 RPC 完成一件事。
#
# 用法（车机侧，全部 ≤40 字节）：
#   sh /data/local/tmp/mmlink.sh c   check  只读：脚本在位/语法/mgrab 进程/端口/历史残留
#   sh /data/local/tmp/mmlink.sh k   kill   只停进程：mgrab + 全部历史 mmhttp 进程
#   sh /data/local/tmp/mmlink.sh w   wipe   清场：停进程 → 删旧地图文件（部署前置）
#   sh /data/local/tmp/mmlink.sh u   up     拉起：已在本就返回 already，绝不重复下发
#   sh /data/local/tmp/mmlink.sh d   down   停止：等价 kill
#
# 口径红线：
#   1) 现役链路只有 mgrab.sh（/data/local/tmp/mgrab.sh + /data/local/tmp/mgrab/ 工作目录
#      + HTTP 18080 /frame.jpg）。mmhttp5/6/7/8/9/10/11/12.sh、mmboot.sh、mminstall.sh、
#      mmconf、mmpurge.sh 全部属于历史链路，只允许被识别为残留并清除，不得再拉起。
#   2) 本脚本不写任何开机自启（init.rc / service.d / p7boot.sh / mmboot.sh 一律不碰），
#      不做后台看门狗，不会被别的进程反向拉起。
#   3) 输出统一单行 KV，便于 30510 单次回包解析。
# =============================================================================

MG_DIR=/data/local/tmp/mgrab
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

SELF=$$

cl_of() { [ -r "/proc/$1/cmdline" ] || return 0; tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null; }

# 历史链路进程判定：见到任一路径关键字即算残留（含旧 busybox httpd 占 9999）
is_old() {
    case "$1" in
    *mmhttp5.sh*|*mmhttp6.sh*|*mmhttp7.sh*|*mmhttp8.sh*|*mmhttp9.sh*) return 0 ;;
    *mmhttp10.sh*|*mmhttp11.sh*|*mmhttp12.sh*) return 0 ;;
    *mmboot.sh*|*mminstall.sh*|*mmpurge.sh*|*mmframe.sh*|*mmstream.sh*) return 0 ;;
    esac
    case "$1" in
    *httpd*)
        case "$1" in
        *"-p 9999"*|*":9999 "*) return 0 ;;
        esac
        ;;
    esac
    return 1
}

# mgrab 活体判定：只认常驻 serve 实例；本脚本自己的一次性调用不算
is_mg() {
    case "$1" in
    *mgrab.sh*) ;;
    *) return 1 ;;
    esac
    case "$1" in
    *" -n "*) return 1 ;;
    *" status"*|*" stop"*|*" once"*|*" lo "*|*" lo"|*" d"*) return 1 ;;
    esac
    return 0
}

mg_pid() {
    _p=$(cat "$MG_PID" 2>/dev/null)
    case "$_p" in
    ''|*[!0-9]*) _p="" ;;
    *) kill -0 "$_p" 2>/dev/null || _p="" ;;
    esac
    if [ -z "$_p" ]; then
        for _d in /proc/[0-9]*; do
            _i=${_d#/proc/}
            [ "$_i" = "$SELF" ] && continue
            _c=$(cl_of "$_i")
            [ -z "$_c" ] && continue
            if is_mg "$_c"; then _p="$_i"; break; fi
        done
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
    _n=0
    for _d in /proc/[0-9]*; do
        _i=${_d#/proc/}
        [ "$_i" = "$SELF" ] && continue
        _c=$(cl_of "$_i")
        [ -z "$_c" ] && continue
        if is_old "$_c"; then _n=$((_n + 1)); fi
    done
    printf '%s' "$_n"
}

old_list() {
    _l=""
    for _d in /proc/[0-9]*; do
        _i=${_d#/proc/}
        [ "$_i" = "$SELF" ] && continue
        _c=$(cl_of "$_i")
        [ -z "$_c" ] && continue
        if is_old "$_c"; then
            for _w in $_c; do
                case "$_w" in
                */mmhttp*.sh|*/mmboot.sh|*/mminstall.sh|*/mmframe.sh|*/mmstream.sh|*/mmpurge.sh|*httpd)
                    _b=${_w##*/}
                    case ",$_l," in *",$_b,"*) ;; *) _l="${_l}${_b}," ;; esac
                    break
                    ;;
                esac
            done
        fi
    done
    _l=${_l%,}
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
    [ -d "$LOGD/www" ] && _n=$((_n + 1))
    [ -d /tmp/mm_state ] && _n=$((_n + 1))
    printf '%s' "$_n"
}

# 只杀历史链路进程；不碰 mgrab（拉起流程里要保留它在跑）
kill_old() {
    _r=0
    while [ "$_r" -lt 3 ]; do
        _r=$((_r + 1))
        for _d in /proc/[0-9]*; do
            _i=${_d#/proc/}
            [ "$_i" = "$SELF" ] && continue
            _c=$(cl_of "$_i")
            [ -z "$_c" ] && continue
            if is_old "$_c"; then
                kill -KILL -"$_i" 2>/dev/null
                kill -KILL "$_i" 2>/dev/null
            fi
        done
        for _f in $OLD_PIDFS; do rm -f "$_f" 2>/dev/null; done
        sleep 0.2
        [ "$(count_old)" = "0" ] && return 0
    done
    [ "$(count_old)" = "0" ]
}

kill_mg() {
    _p=$(mg_pid)
    if [ -n "$_p" ]; then
        kill -KILL -"$_p" 2>/dev/null
        kill -KILL "$_p" 2>/dev/null
    fi
    _r=0
    while [ "$_r" -lt 3 ]; do
        _r=$((_r + 1))
        for _d in /proc/[0-9]*; do
            _i=${_d#/proc/}
            [ "$_i" = "$SELF" ] && continue
            _c=$(cl_of "$_i")
            [ -z "$_c" ] && continue
            if is_mg "$_c"; then
                kill -KILL -"$_i" 2>/dev/null
                kill -KILL "$_i" 2>/dev/null
            fi
        done
        sleep 0.2
        [ -z "$(mg_pid)" ] && break
    done
    rm -f "$MG_PID" 2>/dev/null
    [ -z "$(mg_pid)" ]
}

do_check() {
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

# 只读取证（单条短命令 t）：不给任何控制动作，只把 mgrab 的内部卡点摊开。
#
# 为什么需要它：check 只回报「进程在不在、端口在不在」，而进程在跑、端口也在听，
# 帧却出不来时，真正的原因只写在 mgrab.log 里（pid not found / locate failed /
# eoi not found / frame too short N / frame too long N），这五种卡点对应五种完全
# 不同的修法。此前 check 不回传它，现场只能靠推测归因，v2.2.25-beta59 的
# push_stalled 结论就是这样把锅扣给了「仪表 httpd 没刷新 cur.jpg」。
#
# 字段：cur=cur.jpg 在否 / age=cur.jpg 多少秒没更新（-1 表示取不到 mtime）/
#       st=state 在否（定位过 SOI 才会有）/ win=win.bin 在否 / wb=win.bin 字节数 /
#       lg=mgrab.log 末行（压缩成不含空白的片段，供车机按空格切 KV，截 70 字）/
#       ne=nc.last 出帧层状态（OK=正常 / NONC=无 nc / NCFAIL rc=.. err=..）。
#       beta24：单独回 ne= 是因为采集循环的 eoi/pid 日志会冲掉 lg= 里的 NCFAIL，
#       出帧层失败必须有一个不会被覆盖的专用字段，否则「有帧却取不到」无法归因。
do_tail() {
    _c=0; _a=-1; _st=0; _w=0; _wb=0; _cb=0; _ck=none
    if [ -f "$MG_DIR/cur.jpg" ]; then
        _c=1
        _cb=$(wc -c <"$MG_DIR/cur.jpg" 2>/dev/null | tr -d ' \t')
        [ -n "$_cb" ] || _cb=0
        _ck=$(md5sum "$MG_DIR/cur.jpg" 2>/dev/null | cut -c1-8)
        if [ -z "$_ck" ]; then
            _ck=$(cksum "$MG_DIR/cur.jpg" 2>/dev/null | cut -d' ' -f1)
        fi
        [ -n "$_ck" ] || _ck=none
        _n=$(date +%s 2>/dev/null)
        _m=$(stat -c %Y "$MG_DIR/cur.jpg" 2>/dev/null)
        if [ -n "$_n" ] && [ -n "$_m" ]; then
            _a=$((_n - _m))
        fi
    fi
    [ -f "$MG_DIR/state" ] && _st=1
    if [ -f "$MG_DIR/win.bin" ]; then
        _w=1
        _wb=$(wc -c <"$MG_DIR/win.bin" 2>/dev/null | tr -d ' \t')
        [ -n "$_wb" ] || _wb=0
    fi
    _lg=$(tail -n 1 "$MG_LOG" 2>/dev/null | tr -d '\r' | tr -c 'a-zA-Z0-9:=._,/-' ' ' \
        | tr -s ' ' | cut -c1-70 | tr ' ' '_')
    [ -n "$_lg" ] || _lg=none
    _ne=$(cat "$MG_DIR/nc.last" 2>/dev/null | tr -d '\r' | tr -c 'a-zA-Z0-9:=._-' ' ' \
        | tr -s ' ' | cut -c1-48 | tr ' ' '_')
    [ -n "$_ne" ] || _ne=none
    printf 'ok=1 cur=%s age=%s st=%s win=%s wb=%s ne=%s lg=%s\n' \
        "$_c" "$_a" "$_st" "$_w" "$_wb" "$_ne" "$_lg"
}

# 部署对账（单条短命令 i）：回答「我现在跑的这份，是不是测试端跑通的那一份、参数是不是同一套」。
#
# 为什么必须回读而不是相信记忆：mgrab.sh 的 PROC/PORT/INTERVAL 全部写成 ${X:-缺省} 形式，
# 实际生效值由**启动那一刻的环境变量**决定。测试端在他的 shell 里 export 过任何一项，
# 我这边 setsid 拉起时不带环境变量，跑的就是另一套参数——而症状和「脚本抓不到帧」一模一样。
# 所以这里直接回读：脚本字节数、md5 前 8 位、脚本内缺省值、以及 /proc/PID/environ 里
# 有没有自定义覆盖（ov=1 表示有，参数就不是缺省那套）。
do_info() {
    _vb=0; _vm=none; _vp=none; _vc=none; _ov=0
    if [ -f "$MG_SH" ]; then
        _vb=$(wc -c <"$MG_SH" 2>/dev/null | tr -d ' \t')
        [ -n "$_vb" ] || _vb=0
        _vm=$(md5sum "$MG_SH" 2>/dev/null | cut -c1-8)
        [ -n "$_vm" ] || _vm=none
        _vp=$(grep -m1 '^PORT=' "$MG_SH" 2>/dev/null | grep -o '[0-9][0-9]*' | head -n 1)
        _vc=$(grep -m1 '^PROC=' "$MG_SH" 2>/dev/null | sed 's/.*:-//; s/}.*//' | tr -dc 'a-zA-Z0-9._-')
        [ -n "$_vp" ] || _vp=none
        [ -n "$_vc" ] || _vc=none
    fi
    _mp=$(mg_pid)
    if [ -n "$_mp" ] && [ -r "/proc/$_mp/environ" ]; then
        for _k in PROC PORT INTERVAL MAX_LEN MGRAB_DIR; do
            if tr '\0' '\n' <"/proc/$_mp/environ" 2>/dev/null | grep -q "^$_k="; then
                _ov=1
            fi
        done
    fi
    printf 'ok=1 vb=%s vm=%s vp=%s vc=%s ov=%s mp=%s ver=%s rver=%s\n' \
        "$_vb" "$_vm" "$_vp" "$_vc" "$_ov" "${_mp:-0}" "$(_a=$(mg_ver); echo ${_a:-none})" "$(_a=$(cat "$MG_DIR/ver" 2>/dev/null | tr -dc 'a-zA-Z0-9._-'); echo ${_a:-none})"
}

do_kill() {
    _o0=$(count_old)
    _m0=$(mg_pid)
    kill_mg
    kill_old
    _o=$(count_old)
    _p=$(mg_pid)
    _k=0
    [ "$_o0" -gt "$_o" ] 2>/dev/null && _k=$((_o0 - _o))
    [ -n "$_m0" ] && [ -z "$_p" ] && _k=$((_k + 1))
    printf 'ok=%s mg=%s mgpid=%s old=%s killed=%s oldlist=%s\n' \
        "$([ "$_o" = "0" ] && [ -z "$_p" ] && echo 1 || echo 0)" \
        "$([ -n "$_p" ] && echo 1 || echo 0)" "${_p:-0}" "$_o" "$_k" "$(old_list)"
}

do_wipe() {
    kill_mg
    kill_old
    for _f in $OLD_FILES $OLD_LOGS $OLD_PIDFS; do
        rm -f "$_f" 2>/dev/null
    done
    rm -rf "$LOGD/www" /tmp/mm_state "$TMPD/mmhttp10" "$TMPD/mmhttp9" 2>/dev/null
    # mgrab 工作目录只清「上一轮的帧/状态」，脚本本体保留给 FTP 覆盖
    rm -f "$MG_DIR/state" "$MG_DIR/win.bin" "$MG_DIR/cur.jpg" "$MG_PID" 2>/dev/null
    rm -f "$MG_DIR/mgrab.log" 2>/dev/null
    _o=$(count_old)
    _f=$(count_files)
    _l=$(count_logs)
    printf 'ok=%s mg=0 old=%s files=%s logs=%s filelist=%s\n' \
        "$([ "$_o" = "0" ] && [ "$_f" = "0" ] && echo 1 || echo 0)" \
        "$_o" "$_f" "$_l" "$(file_list)"
}

# 脚本版本标记（mgrab.sh 第 2 行 `# VER=`）：用于「脚本换了、进程还是旧的」对账。
mg_ver() {
    grep -m1 '^# VER=' "$MG_SH" 2>/dev/null | cut -d= -f2 | tr -dc 'a-zA-Z0-9._-'
}

do_up() {
    # 旧链路进程先清掉再谈拉起：mmhttp* 与 mgrab 会同时推进同一个环形游标、抢写 cur.jpg，
    # 历史进程留着就是错的状态，部署/拉起一律先清。
    if [ "$(count_old)" != "0" ]; then
        kill_old >/dev/null 2>&1
    fi
    _p=$(mg_pid)
    _sv=$(mg_ver)
    _rl=0
    if [ -n "$_p" ]; then
        # 换版检测：mgrab.sh 已被 FTP 覆盖成新版本，而 pid 指向的进程还是旧脚本起的。
        # 此时回 already 等于让旧逻辑继续跑（车机拿到的仍是旧参数/旧取帧算法），必须重启。
        _rv=$(cat "$MG_DIR/ver" 2>/dev/null | tr -dc 'a-zA-Z0-9._-')
        if [ -n "$_sv" ] && [ "$_sv" != "$_rv" ]; then
            kill "$_p" 2>/dev/null
            pkill -f "mgrab.sh" 2>/dev/null
            _i=0
            while [ "$_i" -lt 10 ]; do
                sleep 0.2
                _p=$(mg_pid)
                [ -z "$_p" ] && break
                _i=$((_i + 1))
            done
            [ -n "$_p" ] && kill -9 "$_p" 2>/dev/null
            _p=$(mg_pid)
            _rl=1
        fi
    fi
    if [ -n "$_p" ]; then
        # 已在跑：直接回 already，绝不重复下发 serve（这就是「按钮先自检」的落点）
        printf 'ok=1 state=already mg=1 mgpid=%s port=%s old=%s ver=%s\n' "$_p" "$(port_of $MG_PORT)" "$(count_old)" "$(_a=$(mg_ver); echo ${_a:-none})"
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
    # 18080 被历史进程占着时先清场，否则新 serve 起不来
    if [ "$(count_old)" != "0" ] || [ "$(port_of $MG_PORT)" = "1" ]; then
        kill_old >/dev/null 2>&1
    fi
    mkdir -p "$MG_DIR" 2>/dev/null
    setsid sh "$MG_SH" serve >"$MG_LOG" 2>&1 </dev/null &
    _i=0
    while [ "$_i" -lt 15 ]; do
        sleep 0.2
        _p=$(mg_pid)
        [ -n "$_p" ] && break
        _i=$((_i + 1))
    done
    if [ -n "$_p" ]; then
        printf 'ok=1 state=started mg=1 mgpid=%s port=%s old=%s reload=%s ver=%s\n' "$_p" "$(port_of $MG_PORT)" "$(count_old)" "$_rl" "$(_a=$(mg_ver); echo ${_a:-none})"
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
