#!/bin/sh
# ---------------------------------------------------------------------------
# p7setup.sh  v1.4  (2026-12-02)
#
# v1.4 变更（P7Show v2.2.25-beta21）：把「停止」和「清除」做成可信动作，不再只看文件。
#   1) 新增 mm_proc_count()：按 /proc/<pid>/cmdline 全量统计本链路活体进程，
#      口径 = mmboot.sh + mmhttp5.sh + 旧链路三件(mmgrab/mmframe/mmstream)
#      + busybox httpd（仅限 docroot 为本链路 www 或端口为本链路 mmport 的实例，
#      不误杀系统其它 httpd）。status / stop / restore 全部输出 mm_proc=N。
#   2) 新增 kill_mm_all()：先杀守护 mmboot（防止它在停取帧期间把 mmhttp5 重新拉起），
#      再按 mmhttp5 → 旧链路三件 → httpd 的顺序 kill -KILL，最多 3 轮、每轮 sleep 0.3 后
#      重新统计，直到 mm_proc_count=0；同时清 RUND/mm.pid、LOGD/mmboot.pid、
#      /tmp/mm_state 三处状态。旧实现只杀 mmboot.sh / mmhttp5.sh 两个关键字：
#      旧链路 mmgrab/mmframe/mmstream 进程与孤儿 httpd 一律漏杀 —— 脚本文件被 rm 之后
#      进程仍持有已删 inode 继续写 base.txt / live.jpg / push.log，且孤儿 httpd 继续占
#      9999 端口，下一次部署新 httpd bind 失败，现场表现为「刚清完又冒文件、部署起不来」。
#   3) stop / restore-mm 的输出改为真实复核值，不再写死 mm=0 mmpid=0。
#   4) mm_state() 增加 orphan 态：文件全删但进程还在，绝不能报 clean。
#   5) restore-mm 完成后以 mm_proc=0 且 mm_files=0 为清理完成标准，二者缺一即 ok=0。
#
# v1.3 变更（P7Show v2.2.25-beta9，方案 B）：仪表侧只落 1 个文件——「车友方案 SR v1.6.8」
#   的 Go 取数内核 srfwd 二进制。不再投 srfwd.sh 包装脚本，仪表侧没有任何 while+wait
#   重拉壳，链路断开后不会自行复活；拉起、判活、重拉、停止全部由车机 App 侧控制
#   （App 30510 短命令 s1 / t / u / rs）。理由：仪表侧越少活代码越稳，控制权收归车机。
#   v1.2（beta8）为方案 A：srfwd + srfwd.sh 2 件；v1.1（beta7）曾整包照搬车友 11 件。
#
# 仪表侧（i.MX6 / 172.20.1.40）链路唯一控制入口。
# 车机 App 只通过 30510 下发一条短命令，形如：
#     sh /data/p7assist/p7setup.sh s      # start
#     sh /data/p7assist/p7setup.sh t      # stop
#     sh /data/p7assist/p7setup.sh u      # status
#     sh /data/p7assist/p7setup.sh rs     # restore-sr
#     sh /data/p7assist/p7setup.sh rm     # restore-mm
#     sh /data/p7assist/p7setup.sh ca     # cut-autoboot
#     sh /data/p7assist/p7setup.sh s3     # start-fw（经 srboot.sh 拉起，12 件口径）
#     sh /data/p7assist/p7setup.sh u2     # status115（同 u，SR 12 件口径状态）
#
# v2.2.31-sr-port 变更（车友 SRViewer v1.10.115 方案完整移植）：
#   SR 落件由「1 件 srfwd」改为「12 件」（见下方 SR_REQ），srbootinstall.sh 不再投送
#   （用户决策 R4：绝不布置仪表开机自启），历史遗留由本脚本清理口径擦除；
#   sr_state() 判定改为「12 件齐=deployed / 全版本并集清空=clean / 其余=residual」，
#   sr_alive_pid() 不再只认 argv[0]=/data/sr/srfwd，mode 落盘 /data/sr/mode 供状态与自检同源读取。
#   地图链路（mm_*）与 SR 链路（sr_*）判定变量与开关完全独立，互不牵连。
#
# 约束（方案 v1.0 §3 / §5 / §6）：
#   1) 输出恒为单行 KV，同时追加一行到 /data/p7assist/log/p7setup.log；
#   2) 全部子命令幂等，重复执行结果一致；
#   3) 任何 .sh 修改后强制 sh -n 自检，失败立即从 .bak 回滚；
#   4) 撤除全部开机自启：rc.local 自启行、p7boot.sh 中 if/fi 整块、
#      boot_extra.sh 改名停用、srbootinstall 写入的自启段；
#   5) 不依赖 pgrep / ps | grep，判活一律 pidfile + kill -0 + /proc/<pid>/cmdline。
# ---------------------------------------------------------------------------

D=/data/p7assist
PROBE="$D/probe"
LOGD="$D/log"
LOGF="$D/log/p7setup.log"
RUND="$D/run"
CONF="$D/link.conf"

# ---------------- SR 文件清单（v2.2.25-beta9 / 方案 B）---------------------
# SR 取数只采用「车友方案 SR v1.6.8」的仪表侧取数内核：srfwd 常驻二进制（Go 静态编译，
# godbus 客户端，GetAll 只在启动时一次，之后纯信号驱动，帧率最高）。
# 方案 B：仪表侧只落这 1 件，不投 srfwd.sh 包装脚本，仪表侧不跑任何 while+wait 重拉壳。
# 链路断开后由车机 App 侧判定并重新下发 s1（App 侧 SrChejiDeployer 负责重拉），
# 仪表侧不做任何自动复活，避免仪表侧逻辑本身成为故障源。
# 落位 /data/sr/（与 p7assist/probe 分离，避免被助手一键卸载连带删除）：
#   App 30510 → sh /data/p7assist/p7setup.sh s1 → start_one sr → setsid /data/sr/srfwd
# 部署自检只判取数内核 1 件：srfwd 存在且可执行（+x）= ok，缺失 = none，不可执行 = part。
#
# 清除口径（v2.2.25-beta11，用户 2026-12-01 更正）：以「全版本 SR 文件并集」为准，
# 共 12 个文件名，两个落位目录都要清空，12 个全部不存在才算 SR 组件清理干净（自检同口径）。
#   /data/sr            11 件：SR_GRP（方案 B 内核 + beta8 包装 + beta7 车友体系 + 老方案推流链）
#   /data/p7assist/probe 12 件：LEGACY_SR（= SR_GRP + probe_version）
# 只有 srfwd / srfwd.sh / port 参与拉起，其余 10 件是历史遗留，仅清除与自检时使用。
SRDIR=/data/sr
SR_LOG="$SRDIR/log"
# v2.2.31-sr-port：P7Show 移植 SRViewer v1.10.115 后的部署口径。
# /data/sr 落 12 件（与 App 侧 SrDeployer115.SCRIPTS 完全一致，剔除 srbootinstall.sh）
SR_REQ="srboot.sh srbootuninstall.sh srframe.sh srfwd srfwd.sh srkill.sh srmon.awk srmon.sh srparse.awk srstop.sh srstream.sh srwatch.sh"
SR_EXT="port"
SR_ALL="$SR_REQ"
SR_CNT=12
SR_BIN="srfwd"
# 全版本并集（11 件，落 /data/sr）：srfwd（方案 B 取数内核）、srfwd.sh（beta8 包装）、
# srboot*/srwatch/srmon*（beta7 整包照搬的车友启动与看门狗体系）、
# srstream/srframe/srparse（老方案推流 → 取帧 → 解析链）。清除时 11 件全删。
# 清除并集 = 部署 12 件 + srbootinstall.sh（R4 起不再布置仪表自启，该件停用但历史遗留仍需清）
SR_GRP="$SR_REQ srbootinstall.sh"
# 全版本文件名件数：/data/sr 13 件 + probe 14 件 = 27 位（App 侧据此显示「27 位中残留 N 件」）
SR_WIPE_CNT=27
# probe 目录下老方案（beta6 及以前）遗留：按 12 件并集清（SR_GRP + probe_version）
LEGACY_SR="$SR_GRP probe_version"

# 统计 SR 侧残留文件数（0=清理彻底）：/data/sr 11 件 + probe 12 件 = 23 个文件位。
# link.conf 是链路配置（非 SR 组件），只用 conf 字段提示，不计入清理完成判定。
sr_left_count() {
    _lc=0
    for _f in $SR_GRP; do
        [ -f "$SRDIR/$_f" ] && _lc=$((_lc + 1))
    done
    for _f in $LEGACY_SR; do
        [ -f "$PROBE/$_f" ] && _lc=$((_lc + 1))
    done
    printf '%s' "$_lc"
}

# SR 残留文件短清单（逗号分隔，none=无）：自检时直接定位「还剩哪几件没清干净」。
# probe 目录下的件加 p: 前缀，便于区分为历史老方案遗留。
sr_left_list() {
    _ll=""
    for _f in $SR_GRP; do
        [ -f "$SRDIR/$_f" ] && _ll="${_ll}${_f},"
    done
    for _f in $LEGACY_SR; do
        [ -f "$PROBE/$_f" ] && _ll="${_ll}p:${_f},"
    done
    _ll=${_ll%,}
    [ -n "$_ll" ] || _ll=none
    printf '%s' "$_ll"
}

# 残留件来源说明（v2.2.25-beta12）：给每个残留文件标注它属于哪一版、干什么用的。
# 各家车机装过的版本不同，残留组合也不同；只说「还差 3 件」帮不上忙，
# 要说清是「beta7 的看门狗」「老方案的推流链」还是「beta6 的 probe 标记」没清掉。
sr_file_note() {
    case "$1" in
    srfwd)              printf 'beta9+取数内核' ;;
    srfwd.sh)           printf 'beta8包装壳' ;;
    srboot.sh)          printf 'beta7开机自启' ;;
    srbootinstall.sh)   printf 'beta7自启安装器' ;;
    srbootuninstall.sh) printf 'beta7自启卸载器' ;;
    srwatch.sh)         printf 'beta7看门狗' ;;
    srmon.sh)           printf 'beta7监控壳' ;;
    srmon.awk)          printf 'beta7监控解析' ;;
    srstream.sh)        printf '老方案推流' ;;
    srframe.sh)         printf '老方案取帧' ;;
    srparse.awk)        printf '老方案解析' ;;
    probe_version)      printf 'beta6及以前probe标记' ;;
    *)                  printf '未登记' ;;
    esac
}

# 残留明细（v2.2.25-beta12）：逐件给出「在哪个目录 / 哪一版留下的 / 为什么还在」。
# why 四类：
#   run    = srfwd 在运行（这是在提供服务的内核，与残留不同）
#   idle   = srfwd 存在但没在跑（文件在、进程没起）
#   rodir  = 所在目录不可写（remount 未生效或属主不对，删除注定失败）
#   rmfail = 目录可写但文件仍在（多重属性只读 / 被看门狗重建 / 删除未生效）
# 输出：<dir>:<file>@<note>*<why>，逗号分隔，最多 8 项，末尾 +N 表剩余件数，none=无残留
sr_left_detail() {
    _dt=""
    _dn=0
    _dall=0
    for _pair in "srd:$SR_GRP" "p:$LEGACY_SR"; do
        _dk=${_pair%%:*}
        _fs=${_pair#*:}
        if [ "$_dk" = "srd" ]; then _d="$SRDIR"; else _d="$PROBE"; fi
        for _f in $_fs; do
            [ -f "$_d/$_f" ] || continue
            _dall=$((_dall + 1))
            if [ "$_dk" = "p" ]; then _tag="p:$_f"; else _tag="$_f"; fi
            _why=rmfail
            if [ ! -w "$_d" ]; then
                _why=rodir
            elif [ "$_f" = "srfwd" ]; then
                if [ "$(sr_alive_pid)" != "0" ]; then _why=run; else _why=idle; fi
            fi
            if [ "$_dn" -lt 8 ]; then
                _dt="${_dt}${_tag}@$(sr_file_note "$_f")*${_why},"
                _dn=$((_dn + 1))
            fi
        done
    done
    [ "$_dall" -gt 8 ] && _dt="${_dt}+$((_dall - 8)),"
    _dt=${_dt%,}
    [ -n "$_dt" ] || _dt=none
    printf '%s' "$_dt"
}

# SR 三态结论（v2.2.25-beta12 / 用户口径）：
#   clean    = 全版本 12 件一个都不存在（完全清理）
#   deployed = 只存在 /data/sr/srfwd 一件（完整部署只允许 1 个文件）
#   residual = 其余情况：srfwd 之外还有任何件，即判残留，必须先清理再部署
# sr_miss_list：部署口径缺失件短清单（逗号分隔，空=齐；-x 表示存在但不可执行）
sr_miss_list() {
    _ml=""
    for _f in $SR_REQ; do
        if [ ! -f "$SRDIR/$_f" ]; then
            _ml="${_ml}${_f},"
        elif [ "$_f" = "$SR_BIN" ] && [ ! -x "$SRDIR/$_f" ]; then
            _ml="${_ml}${_f}(no-x),"
        fi
    done
    printf '%s' "${_ml%,}"
}

# v2.2.31-sr-port：判定口径改为「部署优先」。
# 旧口径以「残留 1 件且名叫 srfwd」识别部署态；12 件齐落位后 sr_left_count=12，
# 必然被判成 residual —— 这就是「部署成功但自检报残留」的根因。新口径：
#   ① 部署 12 件齐全（srfwd 可执行）→ deployed
#   ② 否则全版本并集 27 位一个不剩 → clean
#   ③ 其余 → residual（另给 sr_miss 缺失件，便于区分「没部署」与「清了一半」）
sr_state() {
    _ml=$(sr_miss_list)
    if [ -z "$_ml" ]; then
        printf 'deployed'
        return 0
    fi
    _sc=$(sr_left_count)
    if [ "$_sc" = "0" ]; then
        printf 'clean'
        return 0
    fi
    printf 'residual'
}

# 取数模式（fwd / mon / stream / unknown）：优先读 srboot.sh 落的 /data/sr/mode，
# 该文件与「真正在跑的进程」同源；文件缺失（旧部署或从未拉起）时按与 srboot.sh
# 完全相同的优先级现算，保证 App 显示与仪表实际行为不打架。
sr_mode_now() {
    _m=$(cat "$SRDIR/mode" 2>/dev/null)
    case "$_m" in
    fwd|mon|stream)
        printf '%s' "$_m"
        return 0 ;;
    esac
    if [ -f "$SRDIR/srfwd" ]; then
        printf 'fwd'
    elif [ -f "$SRDIR/srmon.on" ] && [ -f "$SRDIR/srmon.sh" ]; then
        printf 'mon'
    elif [ -f "$SRDIR/srstream.sh" ]; then
        printf 'stream'
    else
        printf 'unknown'
    fi
}

# 小地图三态结论（同一口径，beta19 HTTP 拉流）：
#   deployed = 新链路 3 件齐全（mmhttp5.sh / mmboot.sh / mmconf）且无旧链路残留
#   clean    = 新旧件全无
#   residual = 其余（含「新件齐但旧 mmgrab/mmframe/mmstream 还在」的半迁移态）
MM_GRP="mmhttp5.sh mmboot.sh mmconf"
# 旧 TCP 推流链路三件：HTTP 方案不与之并存，存在即为未对齐，计入残留判定
MM_LEGACY="mmgrab.sh mmframe.sh mmstream.sh"
# 旧链路残留件数（0 = 旧链路彻底不存在）
mm_legacy_count() {
    _lc=0
    for _f in $MM_LEGACY; do
        [ -f "$PROBE/$_f" ] && _lc=$((_lc + 1))
    done
    printf '%s' "$_lc"
}
mm_left_count() {
    _mc=0
    for _f in $MM_GRP; do
        [ -f "$PROBE/$_f" ] && _mc=$((_mc + 1))
    done
    printf '%s' "$_mc"
}

# 旧链路的产物与状态文件（v1.4 清理口径补齐）。
# 为什么必须计入残留：这些文件本身不会被任何 3 件主件判定覆盖，但它们在盘上就是「旧链路没清干净」，
# 且 www/ 与 /tmp/mm_state 会让下一次部署读到旧帧/旧基线，表现为「重新部署后画面不刷新」。
MM_LEGACY_LOG="base.txt live.jpg push.log mmgrab.out.log mmhttp5.log mmboot.log mmhttp5.out.log mm.out mm.stat mmhttp5.stat mm_state"
# 清理完成专用残留数：三件主文件 + 旧链路三件 + 旧日志/状态 + 帧目录 + 状态目录。
# 与 mm_left_count 的区别：后者只数「新链路应有的 3 件」，用于部署态判定（=3 为齐），
# 不能拿来判「清干净」，否则旧日志一律被当成 0。
mm_residue_count() {
    _rc=0
    for _f in $MM_GRP $MM_LEGACY; do
        [ -f "$PROBE/$_f" ] && _rc=$((_rc + 1))
    done
    for _f in $MM_LEGACY_LOG; do
        [ -f "$LOGD/$_f" ] && _rc=$((_rc + 1))
    done
    [ -d "$LOGD/www" ] && _rc=$((_rc + 1))
    [ -d /tmp/mm_state ] && _rc=$((_rc + 1))
    printf '%s' "$_rc"
}

# 残留明细（逗号分隔，none=无），便于前端直接展示「还差什么」
mm_residue_list() {
    _rl=""
    for _f in $MM_GRP $MM_LEGACY; do
        [ -f "$PROBE/$_f" ] && _rl="${_rl}${_f},"
    done
    for _f in $MM_LEGACY_LOG; do
        [ -f "$LOGD/$_f" ] && _rl="${_rl}log:${_f},"
    done
    [ -d "$LOGD/www" ] && _rl="${_rl}log:www,"
    [ -d /tmp/mm_state ] && _rl="${_rl}tmp:mm_state,"
    _rl=${_rl%,}
    [ -n "$_rl" ] || _rl=none
    printf '%s' "$_rl"
}

mm_state() {
    _mn=$(mm_left_count)
    _lg=$(mm_legacy_count)
    _pc=$(mm_proc_count)
    if [ "$_mn" = "0" ] && [ "$_lg" = "0" ] && [ "$_pc" = "0" ]; then
        # 文件、进程、旧链路三者全无才算 clean（v1.4：只看文件会把「删了文件但进程还在」误报成 clean）
        printf 'clean'
    elif [ "$_mn" = "0" ] && [ "$_lg" = "0" ] && [ "$_pc" != "0" ]; then
        # orphan：脚本文件全删了，但进程还在跑（旧实现漏杀 legacy / httpd 时的典型现场）
        printf 'orphan'
    elif [ "$_lg" != "0" ]; then
        # 旧链路还留着 → 不算 deployed，必须先走一次清除/安装把旧件带走
        printf 'residual'
    elif [ "$_mn" = "3" ] && [ -f "$PROBE/mmconf" ]; then
        printf 'deployed'
    else
        printf 'residual'
    fi
}

# 地图现存件名（v2.2.25-beta12）：自检结论里要说清「残留了什么」，只给件数不够。
mm_left_list() {
    _ml=""
    for _f in $MM_GRP; do
        [ -f "$PROBE/$_f" ] && _ml="${_ml}${_f},"
    done
    # 旧链路残留件同样列出，现场才知道「多出来的是什么」
    for _f in $MM_LEGACY; do
        [ -f "$PROBE/$_f" ] && _ml="${_ml}${_f},"
    done
    _ml=${_ml%,}
    [ -n "$_ml" ] || _ml=none
    printf '%s' "$_ml"
}

# ------------------------- 小地图活体进程（v1.4） ---------------------------
# 主链路两件 + 旧 TCP 推流链路三件。旧链路文件被 rm 之后进程仍活着，会继续往
# base.txt / live.jpg / push.log 写（且日志被 rm 后还会重建），只删文件不可能清干净。
MM_MAIN_PROC="mmboot.sh mmhttp5.sh"
MM_LEGACY_PROC="mmgrab.sh mmframe.sh mmstream.sh"

# 本链路对外端口：mmconf 的 MMHTTP_PORT 优先，其次 link.conf 的 PORT，最后 9999
mm_port_of() {
    _pp=""
    if [ -f "$PROBE/mmconf" ]; then
        _pp=$(sed -n 's/^MMHTTP_PORT=\([0-9][0-9]*\).*/\1/p' "$PROBE/mmconf" 2>/dev/null | tail -1)
    fi
    case "$_pp" in ''|*[!0-9]*) _pp=$(cfg PORT 9999) ;; esac
    case "$_pp" in ''|*[!0-9]*) _pp=9999 ;; esac
    printf '%s' "$_pp"
}

# 本链路活体进程数（0=没有进程）。为什么必须单列：mm_state() 只看文件存在性，
# 文件删光但进程还在时它会报 clean，前端就会把「没停干净」显示成「已清除」。
# httpd 单独处理：busybox httpd 的 cmdline 形如 `busybox httpd -p 9999 -h .../log/www`，
# 不含任何 mm* 关键字，只能按 docroot（本链路 www）或端口反查；按全量 "httpd" 匹配会
# 误杀系统里其它 httpd 服务。
mm_proc_count() {
    _mp=$(mm_port_of)
    _mw="$LOGD/www"
    _n=0
    for _d in /proc/[0-9]*; do
        _pi=${_d#/proc/}
        [ "$_pi" = "$$" ] && continue
        _cl=$(tr '\0' ' ' < "$_d/cmdline" 2>/dev/null)
        [ -z "$_cl" ] && continue
        case "$_cl" in *" -n "*) continue ;; esac
        _hit=0
        for _pt in $MM_MAIN_PROC $MM_LEGACY_PROC; do
            case "$_cl" in *"$_pt"*) _hit=1 ;; esac
        done
        if [ "$_hit" = "0" ]; then
            case "$_cl" in
            *httpd*)
                case "$_cl" in
                *"$_mw"*) _hit=1 ;;
                *" -p $_mp "*) _hit=1 ;;
                *" -p $_mp") _hit=1 ;;
                *":$_mp ") _hit=1 ;;
                esac
                ;;
            esac
        fi
        [ "$_hit" = "1" ] && _n=$((_n + 1))
    done
    printf '%s' "$_n"
}

# 彻底停掉本链路全部活体进程。顺序不可调换，原因逐条写清：
#   1) 必须先杀 mmboot —— 它是守护，若先杀 mmhttp5，它会在下一个 CHK（≤10s）内
#      running 判定失败 → killgrab + startgrab，把取帧进程重新拉起来；
#   2) 再杀 mmhttp5 与旧链路三件 —— 它们的子进程（httpd）随后单独收；
#   3) 最后杀 httpd —— 否则旧 httpd 一直占着 mmport，下一次部署的新 httpd bind 失败，
#      表现为「部署成功但 cur.jpg 拉不到」；
#   4) 每轮结束用 mm_proc_count 复核，最多 3 轮；仍不归零返回 1，调用方必须报 ok=0。
# 同时清三处状态：RUND/mm.pid、LOGD/mmboot.pid（stale pidfile 会让 alive 误判在跑）、
# /tmp/mm_state（落帧状态目录，不清则新实例读到旧基线）。
kill_mm_all() {
    _mp=$(mm_port_of)
    _mw="$LOGD/www"
    _round=0
    while [ "$_round" -lt 3 ]; do
        _round=$((_round + 1))
        for _d in /proc/[0-9]*; do
            _pi=${_d#/proc/}
            [ "$_pi" = "$$" ] && continue
            _cl=$(tr '\0' ' ' < "$_d/cmdline" 2>/dev/null)
            [ -z "$_cl" ] && continue
            case "$_cl" in *" -n "*) continue ;; esac
            _hit=0
            for _pt in $MM_MAIN_PROC $MM_LEGACY_PROC; do
                case "$_cl" in *"$_pt"*) _hit=1 ;; esac
            done
            if [ "$_hit" = "0" ]; then
                case "$_cl" in
                *httpd*)
                    case "$_cl" in
                    *"$_mw"*) _hit=1 ;;
                    *" -p $_mp "*) _hit=1 ;;
                    *" -p $_mp") _hit=1 ;;
                    *":$_mp ") _hit=1 ;;
                    esac
                    ;;
                esac
            fi
            if [ "$_hit" = "1" ]; then
                # 先按进程组杀（setsid 起的实例是组长，能带走 httpd 子进程），再单杀兜底
                kill -KILL -"$_pi" 2>/dev/null
                kill -KILL "$_pi" 2>/dev/null
            fi
        done
        rm -f "$RUND/mm.pid" "$LOGD/mmboot.pid" 2>/dev/null
        rm -rf /tmp/mm_state 2>/dev/null
        sleep 0.3
        if [ "$(mm_proc_count)" = "0" ]; then
            return 0
        fi
    done
    if [ "$(mm_proc_count)" = "0" ]; then
        return 0
    fi
    return 1
}

# SR 必需件就位件数（1=齐全，只剩 srfwd 二进制）
sr_req_count() {
    _rc2=0
    for _f in $SR_REQ; do
        [ -f "$SRDIR/$_f" ] && _rc2=$((_rc2 + 1))
    done
    printf '%s' "$_rc2"
}

# SR 判活（v1.3 / 方案 B）：只认取数内核一个进程——/data/sr/srfwd（Go 二进制）。
# 判据是 /proc/<pid>/cmdline 的 argv[0]（可执行文件路径），不用 ps | grep。
# 为什么取 argv[0] 而不是全串匹配：srfwd 以 `srfwd <PEER> <PORT>` 运行，argv[1] 是对端 IP，
# 拿 argv[1] 判会被 peer 串干扰；而 s1 短命令 / 历史 srfwd.sh 包装的命令行里也含该路径，
# 全串匹配会把父 shell 当成链路在跑（srfwd.sh 里 kill_script_instances 注释记录过同一个坑）。
# v1.2 以前 argv[1] 是 srfwd.sh 脚本路径，方案 B 不再投 srfwd.sh，故改为 argv[0] 判 srfwd。
# pidfile 三条（srfwd.pid / srfwd_sh.pid / run/sr.pid）先印证，再按 /proc 全量兜底。
# 命中则输出该 pid（0=未在跑）。
sr_alive_pid() {
    for _f in "$SRDIR/srfwd.pid" "$SRDIR/srfwd_sh.pid" "$RUND/sr.pid" "$SRDIR/srmon.pid" "$SRDIR/srstream.pid"; do
        _v=$(cat "$_f" 2>/dev/null)
        case "$_v" in ''|*[!0-9]*) continue ;; esac
        kill -0 "$_v" 2>/dev/null || continue
        _a0=$(tr '\0' '\n' < "/proc/$_v/cmdline" 2>/dev/null | sed -n '1p')
        _a1=$(tr '\0' '\n' < "/proc/$_v/cmdline" 2>/dev/null | sed -n '2p')
        case "$_a0" in
        "$SRDIR/srfwd")
            printf '%s' "$_v"
            return 0 ;;
        sh|/bin/sh|busybox|/bin/busybox)
            case "$_a1" in
            "$SRDIR/srfwd.sh"|"$SRDIR/srmon.sh"|"$SRDIR/srstream.sh"|"$SRDIR/srboot.sh")
                printf '%s' "$_v"
                return 0 ;;
            esac ;;
        esac
    done
    # v2.2.31-sr-port：不再只认 argv[0]=/data/sr/srfwd。P7Show 口径下取数进程
    # 可能是 srfwd（fwd 模式）、srmon.sh（mon 模式）、srstream.sh（stream 兜底），
    # 由 srboot.sh 按 /data/sr/srmon.on 与 srfwd 是否存在决定，这里三类都要认。
    for _d in /proc/[0-9]*; do
        _p2=${_d#/proc/}
        [ "$_p2" = "$$" ] && continue
        [ -r "$_d/cmdline" ] || continue
        _a0=$(tr '\0' '\n' < "$_d/cmdline" 2>/dev/null | sed -n '1p')
        _a1=$(tr '\0' '\n' < "$_d/cmdline" 2>/dev/null | sed -n '2p')
        case "$_a0" in
        "$SRDIR/srfwd")
            printf '%s' "$_p2"
            return 0 ;;
        sh|/bin/sh|busybox|/bin/busybox)
            case "$_a1" in
            "$SRDIR/srfwd.sh"|"$SRDIR/srmon.sh"|"$SRDIR/srstream.sh"|"$SRDIR/srboot.sh")
                printf '%s' "$_p2"
                return 0 ;;
            esac ;;
        esac
    done
    printf '0'
}
RC=/etc/rc.local
BOOT="$D/p7boot.sh"
BE="$D/boot_extra.sh"
BE_OFF="$D/boot_extra.sh.disabled"
BE_SR="$D/sr/boot_extra.sh"
BE_PR="$PROBE/boot_extra.sh"
SRS2="/data/sr/srboot.sh"
SRS="$D/sr/srboot.sh"
LOCKD="$RUND/p7setup.lock"

mkdir -p "$LOGD" "$RUND" 2>/dev/null

# ------------------------------ 基础工具 -----------------------------------

ts() { date '+%Y-%m-%dT%H:%M:%S' 2>/dev/null; }

say() {
    printf '%s\n' "$*"
    printf '%s %s\n' "$(ts)" "$*" >> "$LOGF" 2>/dev/null
}

# 日志轮转：> 512KB 截断保留末 256KB
rotate() {
    _sz=$(wc -c < "$LOGF" 2>/dev/null)
    case "$_sz" in ''|*[!0-9]*) _sz=0 ;; esac
    if [ "$_sz" -gt 524288 ]; then
        tail -c 262144 "$LOGF" > "$LOGF.t" 2>/dev/null && cat "$LOGF.t" > "$LOGF" 2>/dev/null
        rm -f "$LOGF.t" 2>/dev/null
    fi
}

cfg() {
    _v=$(grep -m1 "^$1=" "$CONF" 2>/dev/null | sed -n 's/^[^=]*=//p')
    if [ -n "$_v" ]; then printf '%s' "$_v"; else printf '%s' "$2"; fi
}

# pidfile + kill -0 + /proc/<pid>/cmdline 三重判活
alive() {
    _p=$(cat "$1" 2>/dev/null)
    case "$_p" in ''|*[!0-9]*) return 1 ;; esac
    kill -0 "$_p" 2>/dev/null || return 1
    tr '\0' ' ' < "/proc/$_p/cmdline" 2>/dev/null | grep -q "$2" || return 1
    return 0
}

# lock：抢锁 30 x 0.2s = 6s 上限；带 stale 抢占（beta3）。
# 上一轮若在锁内被超时/被杀，锁目录会残留，之后所有命令都抢不到锁，
# 外部表现就是「30510 一直无响应」。用锁目录 mtime 作持锁时刻判据，
# 超过 LOCK_STALE_S 秒即视为残留，直接 rmdir 后重抢，不再永久自锁。
LOCK_STALE_S=20
lock() {
    _i=0
    while [ "$_i" -lt 30 ]; do
        mkdir "$LOCKD" 2>/dev/null && return 0
        _lm=$(date -r "$LOCKD" +%s 2>/dev/null)
        case "$_lm" in ''|*[!0-9]*) _lm=0 ;; esac
        _nn=$(date +%s 2>/dev/null)
        case "$_nn" in ''|*[!0-9]*) _nn=0 ;; esac
        if [ "$_lm" -gt 0 ] && [ "$_nn" -gt 0 ] && [ "$((_nn - _lm))" -ge "$LOCK_STALE_S" ]; then
            rmdir "$LOCKD" 2>/dev/null
            printf '%s lock stale-drop age=%ss\n' "$(ts)" "$((_nn - _lm))" >> "$LOGF" 2>/dev/null
            sleep 0.1
            _i=$((_i + 1))
            continue
        fi
        sleep 0.2
        _i=$((_i + 1))
    done
    return 1
}

unlock() {
    rmdir "$LOCKD" 2>/dev/null
}

# 远端脚本语法自检：0 = 通过
syn() {
    [ -f "$1" ] || return 0
    case "$1" in
        *.awk)
            # v2.2.25-beta5：awk 脚本不能喂给 sh -n（必然语法错，会让 srparse.awk 恒判 part）。
            # 用 awk 自身做语法检查：无输入跑一遍主规则与 END，语法错返回非 0。
            if command -v awk >/dev/null 2>&1; then
                awk -f "$1" < /dev/null > /dev/null 2>&1
                return $?
            fi
            return 0 ;;
    esac
    sh -n "$1" 2>/dev/null
    return $?
}

# ------------------------------ 进程控制 -----------------------------------

# start_one <sr|mm>：成功 echo 1，失败 echo 0；pid 写入 $SPID / $MPID
start_one() {
    _tag=$1
    # ---- SR：v2.2.31-sr-port 起按车友 v1.10.115 的 12 件口径，统一经 srboot.sh 拉起 ----
    if [ "$_tag" = "sr" ]; then
        # v2.2.31-sr-port：拉起入口统一收敛到 srboot.sh。
        # 与 App 侧经 30510 执行 "sh /data/sr/srboot.sh &" 是同一个入口，
        # 模式判定（fwd / mon / stream）、权限兜底、看门狗拉起全部在 srboot.sh 内完成，
        # p7setup.sh 不再自己 exec srfwd，避免两处口径漂移。
        _sp0=$(sr_alive_pid)
        if [ "$_sp0" != "0" ]; then
            echo 1
            return 0
        fi
        # v2.3.0beta10：先补执行位再查缺件。FTP 投送落盘为 644，sr_miss_list 对 srfwd 要求 -x，
        # 旧顺序先查缺件后 chmod → 纯 FTP 部署（30510 暂不可用）后首次打开开关必然报
        # FAIL:miss:srfwd(no-x)，而能补 0755 的 chmod 永远走不到，形成死锁。
        chmod 755 "$SRDIR/srboot.sh" "$SRDIR/srfwd" "$SRDIR/srfwd.sh" "$SRDIR/srstream.sh" \
                  "$SRDIR/srmon.sh" "$SRDIR/srwatch.sh" "$SRDIR/srframe.sh" "$SRDIR/srstop.sh" \
                  "$SRDIR/srkill.sh" "$SRDIR/srbootuninstall.sh" 2>/dev/null
        _ml=$(sr_miss_list)
        if [ -n "$_ml" ]; then
            printf '%s sr-start FAIL:miss:%s\n' "$(ts)" "$_ml" >> "$LOGF" 2>/dev/null
            echo 0
            return 1
        fi
        mkdir -p "$SR_LOG" 2>/dev/null
        # srboot.sh 自带脱会话逻辑；这里再套一层 setsid，确保不占满 30510 执行窗口。
        # v2.3.0beta10：带 SR_DETACHED=1，让 srboot.sh 保留本行重定向到 srboot.out 的日志。
        SR_DETACHED=1 setsid sh "$SRDIR/srboot.sh" >"$LOGD/srboot.out" 2>&1 </dev/null &
        # 拉起即返回：只在 3s 内做一次即时判活，不在 30510 执行窗口里空等。
        _i2=0
        _sp1=0
        while [ "$_i2" -lt 6 ]; do
            sleep 0.5
            _sp1=$(sr_alive_pid)
            [ "$_sp1" != "0" ] && break
            _i2=$((_i2 + 1))
        done
        _mode=$(cat "$SRDIR/mode" 2>/dev/null)
        [ -n "$_mode" ] || _mode=unknown
        if [ "$_sp1" != "0" ]; then
            printf '%s sr-start OK pid=%s mode=%s\n' "$(ts)" "$_sp1" "$_mode" >> "$LOGF" 2>/dev/null
            echo 1
        else
            printf '%s sr-start FAIL:no-proc mode=%s\n' "$(ts)" "$_mode" >> "$LOGF" 2>/dev/null
            echo 0
        fi
        return 0
    fi

    _sc="$PROBE/mmboot.sh"
    _pf="$RUND/mm.pid"
    _pat="mmboot.sh"
    _out="$LOGD/mm.out"
    _arg=""

    if alive "$_pf" "$_pat"; then
        # v1.4（beta21）：只判「守护还在」就返回成功，会把「脚本已换新、进程仍跑旧逻辑」
        # 当成启动成功 —— 这正是部署链路最后一处口径错位。
        # 判据：落盘脚本比守护 pidfile 更新（pidfile 在启动时写入，可近似当作启动时刻），
        # 就必须先全停再重启，让磁盘上的版本成为正在跑的版本。
        _restart=0
        if [ "$_tag" = "mm" ] && [ -f "$PROBE/mmhttp5.sh" ] && [ -f "$_pf" ]; then
            _sm=$(date -r "$PROBE/mmhttp5.sh" +%s 2>/dev/null)
            _pm=$(date -r "$_pf" +%s 2>/dev/null)
            case "$_sm" in ''|*[!0-9]*) _sm=0 ;; esac
            case "$_pm" in ''|*[!0-9]*) _pm=0 ;; esac
            if [ "$_sm" -gt 0 ] && [ "$_pm" -gt 0 ] && [ "$_sm" -ge "$_pm" ]; then
                _restart=1
            fi
        fi
        if [ "$_restart" = "0" ]; then
            echo 1
            return 0
        fi
        printf '%s mm-start restart reason=script-newer\n' "$(ts)" >> "$LOGF" 2>/dev/null
        kill_mm_all >/dev/null 2>&1
    fi
    if [ ! -f "$_sc" ]; then
        echo 0
        return 1
    fi

    # v2.2.25-beta4（D4）：地图链路拉起前做语法/存在性预检并把原因写进 p7setup.log，
    # 避免「脚本坏 → 拉起即退 → mmboot.log 0 字节 → 现场无任何痕迹」。
    # 仅对 mm 生效；sr 分支保持 beta3 行为不变。
    if [ "$_tag" = "mm" ]; then
        _bads=""
        for _f in "$PROBE/mmhttp5.sh" "$PROBE/mmboot.sh"; do
            if [ ! -f "$_f" ]; then
                _bads="$_bads ${_f##*/}=miss"
                continue
            fi
            sh -n "$_f" 2>/dev/null || _bads="$_bads ${_f##*/}=syn"
        done
        [ -f "$PROBE/mmconf" ] || _bads="$_bads mmconf=miss"
        if [ -n "$_bads" ]; then
            printf '%s mm-precheck FAIL:%s\n' "$(ts)" "$_bads" >> "$LOGF" 2>/dev/null
            echo 0
            return 1
        fi
        # v1.4（beta21）：启动前清掉上一轮留下的帧与状态目录。
        # 不清的后果有两个，都表现为「部署后判活结论与实际不符」：
        #   1) 旧 cur.jpg 还在，新进程尚未出帧时自检读到旧帧 → 判成活（假活）；
        #   2) 旧 mmhttp5.log 的 STAT 行还在，守护拿旧 n / 旧 md5 起步 → 首轮就判冻结或误报在动。
        # 日志不直接删，改名 .prev 留档：新进程从空日志开始，同时不丢现场证据。
        rm -rf "$LOGD/www" /tmp/mm_state 2>/dev/null
        if [ -f "$LOGD/mmhttp5.log" ]; then
            mv -f "$LOGD/mmhttp5.log" "$LOGD/mmhttp5.log.prev" 2>/dev/null
        fi
        rm -f "$LOGD/mmhttp5.stat" "$LOGD/mm.stat" "$LOGD/mm_state" 2>/dev/null
        # 旧链路（mmgrab / mmframe / mmstream）自 beta19 起不再投送、不再使用。
        # 部署阶段只要在盘上看到就删掉，并清掉它们写下的产物：
        # 这些文件留着没有任何用处，却会被人手或旧自启行重新拉起，与本链路抢 9999 端口。
        for _lf in mmgrab.sh mmframe.sh mmstream.sh; do
            if [ -f "$PROBE/$_lf" ]; then
                rm -f "$PROBE/$_lf" 2>/dev/null
                printf '%s mm-start drop-legacy file=%s\n' "$(ts)" "$_lf" >> "$LOGF" 2>/dev/null
            fi
        done
        for _lf in base.txt live.jpg push.log mmgrab.out.log; do
            if [ -f "$LOGD/$_lf" ]; then
                rm -f "$LOGD/$_lf" 2>/dev/null
                printf '%s mm-start drop-legacy log=%s\n' "$(ts)" "$_lf" >> "$LOGF" 2>/dev/null
            fi
        done
        # stale pidfile（进程已死但文件还在）会让下一轮 alive 误判，拉起前先清掉
        if [ -f "$_pf" ]; then
            _oldp=$(cat "$_pf" 2>/dev/null)
            case "$_oldp" in
            ''|*[!0-9]*) rm -f "$_pf" 2>/dev/null ;;
            *) kill -0 "$_oldp" 2>/dev/null || rm -f "$_pf" 2>/dev/null ;;
            esac
        fi
    fi

    # 以子 shell 自报 pid 后 exec，保证 pidfile 记录的就是真实工作进程
    setsid sh -c "echo \$\$ > $_pf; exec nice -n 10 sh $_sc $_arg" \
        >"$_out" 2>&1 </dev/null &
    sleep 1
    if alive "$_pf" "$_pat"; then
        echo 1
    else
        echo 0
    fi
}

# stop_one <sr|mm>：杀进程组 + 补杀逃逸子进程 + 删 pidfile；幂等
stop_one() {
    _tag=$1
    if [ "$_tag" = "mm" ]; then
        # v1.4：小地图停止统一交给 kill_mm_all —— 旧实现只按 mmboot.sh / mmhttp5.sh 两个
        # 关键字扫 /proc，旧链路三件（mmgrab/mmframe/mmstream）与孤儿 busybox httpd 全都漏杀，
        # 结果「脚本删了、进程照跑、端口照占」。返回 1 表示复核后仍有进程残留。
        kill_mm_all
        return $?
    fi
    if [ "$_tag" = "sr" ]; then
        _pf="$RUND/sr.pid"
        # 取数内核进程集（方案 B 只有 srfwd 二进制）。_pap 额外覆盖 beta8 投过的 srfwd.sh
        # 包装、beta7 整包投送过的车友体系进程（srboot / srwatch / srstream / srmon）
        # 与老方案 probe 遗留进程，保证从 beta7/beta8 升级过来时第一次停止就能清干净。
        _pa="$SRDIR/srfwd"
        _pb="$SRDIR/srfwd.sh"
        _pap="$_pa $_pb $SRDIR/srboot.sh $SRDIR/srwatch.sh $SRDIR/srstream.sh $SRDIR/srmon.sh $PROBE/srfwd $PROBE/srstream.sh $PROBE/srframe.sh $PROBE/srwatch.sh"
    else
        _pf="$RUND/mm.pid"
        _pa="mmboot.sh"
        _pb="mmhttp5.sh"
        _pap="$_pa $_pb"
    fi

    _p=$(cat "$_pf" 2>/dev/null)
    case "$_p" in
    ''|*[!0-9]*) _p="" ;;
    esac
    if [ -n "$_p" ]; then
        kill -TERM -"$_p" 2>/dev/null || kill -TERM "$_p" 2>/dev/null
        _i=0
        while [ "$_i" -lt 10 ]; do
            kill -0 "$_p" 2>/dev/null || break
            sleep 0.2
            _i=$((_i + 1))
        done
        kill -KILL -"$_p" 2>/dev/null
        kill -KILL "$_p" 2>/dev/null
    fi

    for _d in /proc/[0-9]*; do
        _pid=${_d#/proc/}
        [ "$_pid" = "$$" ] && continue
        _c=$(tr '\0' ' ' < "$_d/cmdline" 2>/dev/null)
        _hit=0
        case "$_c" in
        *"$_pa"*|*"$_pb"*) _hit=1 ;;
        esac
        if [ "$_hit" = "0" ]; then
            for _pt in $_pap; do
                case "$_c" in *"$_pt"*) _hit=1 ;; esac
            done
        fi
        [ "$_hit" = "1" ] && kill -KILL "$_pid" 2>/dev/null
    done

    # 兜底二次扫描（仅 SR）：存量机上可能还跑着 beta8 的 srfwd.sh 包装，它的 while + wait
    # 会在 srfwd 被杀后 sleep 2 再拉一个，新进程可能落在首轮 /proc 快照之外；
    # 睡眠后按同一组模式串再清一轮，确保不留残兵。方案 B 自身无重拉壳，不会再生。
    if [ "$_tag" = "sr" ]; then
        sleep 1
        for _d in /proc/[0-9]*; do
            _pid=${_d#/proc/}
            [ "$_pid" = "$$" ] && continue
            _c=$(tr '\0' ' ' < "$_d/cmdline" 2>/dev/null)
            _hit=0
            for _pt in $_pap; do
                case "$_c" in *"$_pt"*) _hit=1 ;; esac
            done
            [ "$_hit" = "1" ] && kill -KILL "$_pid" 2>/dev/null
        done
    fi

    rm -f "$_pf" 2>/dev/null
    # v34：mmboot 自己的锁文件（$LOGD/mmboot.pid）不在 RUND 下，一并清掉，避免残留误导判活
    if [ "$_tag" = "mm" ]; then
        rm -f "$LOGD/mmboot.pid" 2>/dev/null
    fi
    if [ "$_tag" = "sr" ]; then
        rm -f "$SRDIR/srfwd.pid" "$SRDIR/srfwd_sh.pid" \
              "$SRDIR/srwatch.pid" "$SRDIR/srmon.pid" 2>/dev/null
    fi
    sleep 1
}

# pid_of <sr|mm>：SR 以车友方案的真实工作进程 pid 为准（srfwd.pid → srfwd_sh.pid → run/sr.pid），
# 全部要过 kill -0 校验，避免把已退出的 shell 当成链路在跑。
pid_of() {
    if [ "$1" = "sr" ]; then
        for _f in "$SRDIR/srfwd.pid" "$SRDIR/srfwd_sh.pid" "$RUND/sr.pid"; do
            _v=$(cat "$_f" 2>/dev/null)
            case "$_v" in ''|*[!0-9]*) continue ;; esac
            kill -0 "$_v" 2>/dev/null || continue
            _c=$(tr '\0' ' ' < "/proc/$_v/cmdline" 2>/dev/null)
            case "$_c" in
            *srfwd*|*srboot*|*srwatch*|*srstream*|*srmon*)
                printf '%s' "$_v"
                return 0 ;;
            esac
        done
        _q=$(sr_alive_pid)
        printf '%s' "$_q"
        return 0
    fi
    # 地图链路（v34）：pidfile 里的 pid 必须先过 kill -0 与 cmdline 双重校验再回显，
    # 否则已退出的 shell 的 pid 会被原样输出，现场就会出现「mm=0 但 mmpid=9415」的假阳性。
    _p=$(cat "$RUND/$1.pid" 2>/dev/null)
    case "$_p" in ''|*[!0-9]*) _p=0 ;; esac
    if [ "$_p" != "0" ]; then
        if ! kill -0 "$_p" 2>/dev/null; then
            _p=0
        else
            _c=$(tr '\0' ' ' < "/proc/$_p/cmdline" 2>/dev/null)
            case "$_c" in
            *mmboot*|*mmhttp*) ;;
            *) _p=0 ;;
            esac
        fi
    fi
    printf '%s' "$_p"
}

run_state() {
    if [ "$(sr_alive_pid)" != "0" ]; then _sr=1; else _sr=0; fi
    if alive "$RUND/mm.pid" mmboot.sh; then _mm=1; else _mm=0; fi
}

# ------------------------------ 撤自启 -------------------------------------

# 统计残留自启痕迹（rc.local 行数 + p7boot.sh 命中数 + boot_extra 是否在用）
autoboot_count() {
    _n=0
    if [ -f "$RC" ]; then
        _c=$(grep -c -e 'boot_extra\.sh' -e 'srboot\.sh' "$RC" 2>/dev/null)
        case "$_c" in ''|*[!0-9]*) _c=0 ;; esac
        _n=$((_n + _c))
    fi
    if [ -f "$BOOT" ]; then
        _c=$(grep -c -e 'boot_extra\.sh' -e 'srboot\.sh' "$BOOT" 2>/dev/null)
        case "$_c" in ''|*[!0-9]*) _c=0 ;; esac
        _n=$((_n + _c))
    fi
    # 说明（v2.2.25-beta7）：/data/sr/srboot.sh 是车友方案受控启动脚本，部署后常驻，
    # 由 App 短命令拉起，不属于「开机自启痕迹」，故不计入本统计。
    for _f in "$BE" "$BE_SR" "$BE_PR" "$SRS"; do
        [ -f "$_f" ] && _n=$((_n + 1))
    done
    printf '%s' "$_n"
}

# 步骤 A：rc.local 行删除（只读根不可写时输出 RC_RO，靠 boot_extra 改名等效停用）
cut_rc() {
    if [ ! -f "$RC" ]; then
        echo "RC_NOT_FOUND"
        return 0
    fi
    _hit=$(grep -c -e 'boot_extra\.sh' -e 'srboot\.sh' "$RC" 2>/dev/null)
    case "$_hit" in ''|*[!0-9]*) _hit=0 ;; esac
    if [ "$_hit" -eq 0 ]; then
        echo "RC_ALREADY"
        return 0
    fi
    cp -f "$RC" "$RC.bak_p7setup" 2>/dev/null
    _tmp="$RC.p7tmp"
    grep -v -e 'boot_extra\.sh' -e 'srboot\.sh' "$RC.bak_p7setup" > "$_tmp" 2>/dev/null
    if [ ! -s "$_tmp" ]; then
        echo "RC_TMP_FAIL"
        rm -f "$_tmp" 2>/dev/null
        return 1
    fi
    if ! syn "$_tmp"; then
        echo "RC_SYNTAX_FAIL"
        rm -f "$_tmp" 2>/dev/null
        return 1
    fi
    if cat "$_tmp" > "$RC" 2>/dev/null; then
        sync
        rm -f "$_tmp" 2>/dev/null
        _left=$(grep -c -e 'boot_extra\.sh' -e 'srboot\.sh' "$RC" 2>/dev/null)
        case "$_left" in ''|*[!0-9]*) _left=-1 ;; esac
        echo "RC_OK $_left"
        return 0
    fi
    rm -f "$_tmp" 2>/dev/null
    echo "RC_RO"
    return 1
}

# 步骤 B：p7boot.sh 中 boot_extra.sh / srboot.sh 段整块删除（if/fi 配对），失败回滚
cut_p7boot() {
    if [ ! -f "$BOOT" ]; then
        echo "BOOT_NOT_FOUND"
        return 0
    fi
    _hit=$(grep -c -e 'boot_extra\.sh' -e 'srboot\.sh' "$BOOT" 2>/dev/null)
    case "$_hit" in ''|*[!0-9]*) _hit=0 ;; esac
    if [ "$_hit" -eq 0 ]; then
        echo "BOOT_ALREADY"
        return 0
    fi
    cp -f "$BOOT" "$BOOT.bak_p7setup" 2>/dev/null
    awk '
    {
        if (blk == 1) {
            if ($0 ~ /(^|[;&|[:space:]])fi([;|[:space:]]|$)/) { blk = 0 }
            next
        }
        if ($0 ~ /boot_extra\.sh/ || $0 ~ /srboot\.sh/) {
            if ($0 ~ /(^|[;&|[:space:]])if[[:space:]]/) { blk = 1 }
            next
        }
        print
    }' "$BOOT.bak_p7setup" > "$BOOT.p7tmp" 2>/dev/null

    if [ ! -s "$BOOT.p7tmp" ]; then
        echo "BOOT_TMP_FAIL"
        rm -f "$BOOT.p7tmp" 2>/dev/null
        return 1
    fi
    if ! syn "$BOOT.p7tmp"; then
        cp -f "$BOOT.bak_p7setup" "$BOOT" 2>/dev/null
        rm -f "$BOOT.p7tmp" 2>/dev/null
        echo "BOOT_SYNTAX_FAIL ROLLBACK_DONE"
        return 1
    fi
    if cat "$BOOT.p7tmp" > "$BOOT" 2>/dev/null && syn "$BOOT"; then
        sync
        rm -f "$BOOT.p7tmp" 2>/dev/null
        _left=$(grep -c -e 'boot_extra\.sh' -e 'srboot\.sh' "$BOOT" 2>/dev/null)
        case "$_left" in ''|*[!0-9]*) _left=-1 ;; esac
        if [ "$_left" = "0" ]; then
            echo "BOOT_OK 0"
            return 0
        fi
        # 现场 p7boot.sh 结构与文档不一致（引用不在 if/fi 块内）：不阻塞，
        # 原文件保持可执行形态并留下日志与备份，交由 boot_extra 改名等效停用。
        echo "BOOT_STRUCT_MISMATCH $_left"
        return 0
    fi
    cp -f "$BOOT.bak_p7setup" "$BOOT" 2>/dev/null
    rm -f "$BOOT.p7tmp" 2>/dev/null
    echo "BOOT_WRITE_FAIL ROLLBACK_DONE"
    return 1
}

# 步骤 C：boot_extra.sh 改名停用（最低风险停用方式，保留证据文件）
cut_boot_extra() {
    _hit=0
    _fail=0
    for _f in "$BE" "$BE_SR" "$BE_PR"; do
        if [ -f "$_f" ]; then
            _hit=$((_hit + 1))
            mv -f "$_f" "$_f.disabled" 2>/dev/null
            [ -f "$_f" ] && _fail=$((_fail + 1))
        fi
    done
    if [ "$_fail" -gt 0 ]; then
        echo "BE_FAIL"
        return 1
    fi
    if [ "$_hit" -gt 0 ]; then
        echo "BE_DISABLED"
        return 0
    fi
    if [ -f "$BE_OFF" ]; then
        echo "BE_ALREADY"
    else
        echo "BE_ABSENT"
    fi
    return 0
}

# 步骤 D：停用 srbootinstall 写入的自启入口（p7boot.sh 副本 + /data/sr 侧入口）
cut_srboot_entry() {
    _hit=0
    _fail=0
    for _f in "$SRS" "$SRS2"; do
        if [ -f "$_f" ]; then
            _hit=$((_hit + 1))
            mv -f "$_f" "$_f.disabled" 2>/dev/null
            [ -f "$_f" ] && _fail=$((_fail + 1))
        fi
    done
    if [ "$_fail" -gt 0 ]; then
        echo "SB_FAIL"
        return 1
    fi
    if [ "$_hit" -gt 0 ]; then
        echo "SB_DISABLED"
        return 0
    fi
    if [ -f "$SRS.disabled" ]; then
        echo "SB_ALREADY"
    else
        echo "SB_ABSENT"
    fi
    return 0
}

do_cut() {
    rotate
    if ! lock; then
        say "ok=0 cmd=cut-autoboot err=busy"
        exit 1
    fi
    _rc=$(cut_rc)
    _boot=$(cut_p7boot)
    _be=$(cut_boot_extra)
    _sb=$(cut_srboot_entry)
    unlock
    _left=$(autoboot_count)
    say "ok=1 cmd=cut-autoboot rc=$_rc p7boot=$_boot be=$_be srboot=$_sb left=$_left"
}

# ------------------------------ 子命令 -------------------------------------

do_start() {
    rotate
    if ! lock; then
        say "ok=0 cmd=start err=busy"
        exit 1
    fi
    _sr=$(start_one sr)
    _mm=$(start_one mm)
    unlock
    _sp=$(pid_of sr)
    _mp=$(pid_of mm)
    say "ok=1 cmd=start sr=$_sr srpid=$_sp mm=$_mm mmpid=$_mp"
}

do_stop() {
    rotate
    if ! lock; then
        say "ok=0 cmd=stop err=busy"
        exit 1
    fi
    stop_one sr
    _mms=1
    stop_one mm || _mms=0
    _mpc=$(mm_proc_count)
    _srl=$(sr_alive_pid)
    unlock
    # v1.4：ok 由「复核结果」决定，而不是由「命令跑过了」决定。
    # 只要还有本链路进程活着就是失败：前端拿到 ok=0 才会拦下后续部署，
    # 避免在旧进程仍占端口的状态下投送新脚本，最后表现为「部署成功但画面不对」。
    if [ "$_mms" = "0" ] || [ "$_mpc" != "0" ]; then
        say "ok=0 cmd=stop err=mm_proc_alive mm_proc=$_mpc mm_files=$(mm_left_count) mm_left=$(mm_left_list) mm_state=$(mm_state) sr=$(sr_alive_pid)"
        exit 1
    fi
    say "ok=1 cmd=stop sr=$([ "$_srl" = "0" ] && echo 0 || echo 1) srpid=$_srl mm=0 mmpid=0 mm_proc=0 mm_files=$(mm_left_count) mm_state=$(mm_state)"
}

# do_start_one <sr|mm>：只拉起指定链路（v2.2.25-beta6 主页 SR / 地图按钮单控用）
# 与 do_start 的差异：不含另一条链路，避免「开 SR 顺手把地图也拉起来」。
do_start_one() {
    _tag=$1
    case "$_tag" in
    sr|mm) ;;
    *) say "ok=0 cmd=start_one err=bad_tag"; exit 2 ;;
    esac
    rotate
    if ! lock; then
        say "ok=0 cmd=start_$_tag err=busy"
        exit 1
    fi
    _r=$(start_one "$_tag")
    unlock
    _p=$(pid_of "$_tag")
    say "ok=1 cmd=start_$_tag $_tag=$_r pid=$_p srpid=$(pid_of sr) mmpid=$(pid_of mm)"
}

# do_stop_one <sr|mm>：只停指定链路，另一条链路保持原状
do_stop_one() {
    _tag=$1
    case "$_tag" in
    sr|mm) ;;
    *) say "ok=0 cmd=stop_one err=bad_tag"; exit 2 ;;
    esac
    rotate
    if ! lock; then
        say "ok=0 cmd=stop_$_tag err=busy"
        exit 1
    fi
    _sts=1
    stop_one "$_tag" || _sts=0
    _pc="0"
    if [ "$_tag" = "mm" ]; then
        _pc=$(mm_proc_count)
    fi
    unlock
    # v1.4：mm 停止必须由 mm_proc 复核结果决定 ok，残留一个 httpd 也算失败
    if [ "$_sts" = "0" ] || [ "$_pc" != "0" ]; then
        say "ok=0 cmd=stop_$_tag err=proc_alive proc=$_pc mm_proc=$(mm_proc_count) mm_files=$(mm_left_count) mm_state=$(mm_state)"
        exit 1
    fi
    say "ok=1 cmd=stop_$_tag $_tag=0 pid=0 mm_proc=$(mm_proc_count) mm_files=$(mm_left_count) srpid=$(pid_of sr) mmpid=$(pid_of mm)"
}

base_state() {
    if [ ! -f "$LOGD/base.txt" ]; then
        echo none
        return
    fi
    _now=$(date +%s 2>/dev/null)
    _mt=$(date -r "$LOGD/base.txt" +%s 2>/dev/null)
    case "$_now" in ''|*[!0-9]*) _now=0 ;; esac
    case "$_mt" in ''|*[!0-9]*) _mt=0 ;; esac
    if [ "$_now" -gt 0 ] && [ "$_mt" -gt 0 ] && [ $((_now - _mt)) -lt 60 ]; then
        echo fresh
    else
        echo stale
    fi
}

# ------------------------- 地图运行态判据（v34 / 方案 B）---------------------
# 背景：beta4 及以前 do_verify 只看「文件在不在 + sh -n」，文件齐就报 mm=ok，
# 于是 mmboot 自锁从未跑起来也显示「链路完整」。以下三个函数把运行态补上：
#   mmboot_lock     mmboot 守护锁（v34 pidfile）归属：pid 存活且 cmdline 指向 mmboot.sh 才认
#   mm_proc_pid     指定脚本的存活 pid（/proc 扫描，排除自身），无则 none
#   mmboot_lastline mmboot.log 末条启动结论：BOOT-OK / already-running / none
mmboot_lock() {
    _mkf="$LOGD/mmboot.pid"
    [ -f "$_mkf" ] || { printf 'none'; return; }
    _mkp=$(cat "$_mkf" 2>/dev/null)
    case "$_mkp" in ''|*[!0-9]*) printf 'stale'; return ;; esac
    kill -0 "$_mkp" 2>/dev/null || { printf 'stale'; return; }
    _mkc=$(tr '\0' ' ' < "/proc/$_mkp/cmdline" 2>/dev/null)
    case "$_mkc" in
    *mmboot.sh*) printf '%s' "$_mkp" ;;
    *) printf 'stale' ;;
    esac
}

mm_proc_pid() {
    _mpn=""
    for _mpd in /proc/[0-9]*; do
        _mpq=${_mpd#/proc/}
        [ "$_mpq" = "$$" ] && continue
        _mpc=$(tr '\0' ' ' < "$_mpd/cmdline" 2>/dev/null)
        [ -z "$_mpc" ] && continue
        case "$_mpc" in
        *"$1"*) _mpn=$_mpq; break ;;
        esac
    done
    [ -n "$_mpn" ] || _mpn=none
    printf '%s' "$_mpn"
}

mmboot_lastline() {
    [ -f "$LOGD/mmboot.log" ] || { printf 'none'; return; }
    _mbl=$(tail -n 200 "$LOGD/mmboot.log" 2>/dev/null | grep -e 'BOOT-OK' -e 'already running' | tail -1)
    case "$_mbl" in
    *BOOT-OK*) printf 'BOOT-OK' ;;
    *"already running"*) printf 'already-running' ;;
    *) printf 'none' ;;
    esac
}

# ------------------- 地图可显示性合成判据（beta19 / HTTP 拉流）---------------------
# 背景：早期 do_verify 的 mm=ok 只看「文件齐 + sh -n 过」，do_status 的 grab/boot 更是把
# mmpid 抄两遍，于是「mmboot 守护在、取帧进程早已退出」也报链路完整、地图开。此函数把判据
# 收敛成「画面到底有没有真的出来」：
#   守护锁活 -> mmhttp5 取帧进程活 -> 帧文件 cur.jpg 合法(1000~60000B)
#   -> 画面内容真的在变（mmhttp5.log 的 STAT md5= 与上一次采样不同）
# v36 修订（画面冻结故障后）：原来的第四环是「计数在增 或 cur.jpg mtime 年龄≤5s」，
# 这两条都识别不了冻结——冻结时 n 照涨、cur.jpg 每 3 秒被重写一次 mtime 永远新鲜，
# 于是自检一律报「可显示」，而人眼看的是同一张静止的旧图。现在改以内容指纹为准：
# md5 不变就是 frame_frozen，与 n、mtime 是否好看无关；取帧脚本为旧版（无 md5 字段）时
# 才退回计数级判据，并在输出里把 mm_md5=none 显式暴露出来，不让降级悄悄发生。
# 输出（全局赋值，函数体在 ash 里同 shell 执行，无子 shell 丢失问题）：
#   MR_LIVE   1=可显示 / 0=不可显示
#   MR_WHY    ok|boot_dead|grab_dead|base_bad|frame_frozen|pending
#   MR_BASE   帧文件 ok|bad|none
#   MR_FRAME  cur.jpg 字节数（none=无文件）
#   MR_PUSH   mmhttp5.log 末条 STAT 行的累计落帧数 n（-1=无日志或无 STAT 行）
#   MR_DELTA  较上次采样增量（-1=首次采样，无法判断增长）
#   MR_MD5    末条 STAT 的内容指纹（none=取帧脚本不提供 md5，判据已降级）
#   MR_TICK   末条 STAT 的帧 tick（-1=不提供）
#   MR_MD5F   1=内容已变 / 0=连续两次采样内容都不变（冻结）/ -1=无新采样、不可比或仅一次相同
#   MR_AGE    cur.jpg 距今秒数（none=无文件）。仅作描述字段，不再单独作为健康依据。
#
# 文件年龄：现场仪表是 BusyBox 1.20.2，date -r 与 stat -c 的支持情况因构建而异
# （mmboot v34 用的是 stat -c %Y）。两个都试，谁先给出合法数字就用谁；
# 两路都失败才返回 none——不能因为取时间失败就把「画面新鲜」误判成「没有画面」。
age_of() {
    [ -f "$1" ] || { echo none; return; }
    _an=$(date +%s 2>/dev/null)
    case "$_an" in ''|*[!0-9]*) _an=0 ;; esac
    _am=$(stat -c %Y "$1" 2>/dev/null)
    case "$_am" in ''|*[!0-9]*) _am=$(date -r "$1" +%s 2>/dev/null) ;; esac
    case "$_an$_am" in
    ''|*[!0-9]*) echo none ;;
    *) [ "$_an" -ge "$_am" ] && echo $((_an - _am)) || echo 0 ;;
    esac
}
mm_runtime() {
    MR_LIVE=0
    MR_WHY=ok
    # 1) 帧文件：仪表侧 HTTP 服务的落盘帧 /data/p7assist/log/www/cur.jpg。
    #    HTTP 拉流方案没有共享内存基址重定位这一步，取代它的是「帧文件是否合法可用」：
    #    尺寸必须落在 1000~60000 字节（mmhttp5.sh 的 MIN_LEN/MAX_LEN 同口径），坏帧不算供帧。
    MR_BASE=none
    MR_FRAME=none
    _rcur="$LOGD/www/cur.jpg"
    if [ -f "$_rcur" ]; then
        _rsz=$(wc -c < "$_rcur" 2>/dev/null | tr -d ' \n')
        case "$_rsz" in
        ''|*[!0-9]*) _rsz=0 ;;
        esac
        if [ "$_rsz" -gt 1000 ] && [ "$_rsz" -lt 60000 ]; then
            MR_BASE=ok
            MR_FRAME=$_rsz
        else
            MR_BASE=bad
        fi
    fi
    # 2) 供帧计数：mmhttp5.log 末条 STAT 行的 n（累计落帧数）。
    #    不能用日志行数代替——重扫、失败同样会刷行数，那正是「日志在长、地图全黑」的假阳性来源。
    MR_PUSH=-1
    MR_DELTA=-1
    _rhlog="$LOGD/mmhttp5.log"
    if [ -f "$_rhlog" ]; then
        # 用 " s n=" 定位：STAT 行里 rescan= 的尾部也含 "n="，误用 ".*n=" 会永远读到 rescan=0
        _rpc=$(sed -n 's/^.* s n=\([0-9][0-9]*\) .*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rpc" in
        ''|*[!0-9]*) MR_PUSH=-1 ;;
        *) MR_PUSH=$_rpc ;;
        esac
    fi
    _rprev=$(cat "$RUND/mm.push" 2>/dev/null)
    case "$_rprev" in
    ''|*[!0-9]*) _rprev=-1 ;;
    esac
    if [ "$MR_PUSH" -ge 0 ] && [ "$_rprev" -ge 0 ]; then
        MR_DELTA=$((MR_PUSH - _rprev))
        [ "$MR_DELTA" -lt 0 ] && MR_DELTA=-1
    fi
    if [ "$MR_PUSH" -ge 0 ]; then
        mkdir -p "$RUND" 2>/dev/null
        printf '%s' "$MR_PUSH" > "$RUND/mm.push" 2>/dev/null
    fi
    # 3) 内容级取证（v36 新增，本次「画面冻结」故障的直接产物）
    #    背景：beta19 现场画面长期不动，而 n 在涨、cur.jpg mtime 每 3 秒刷新、HTTP 200、
    #    尺寸合法 —— 旧判据里「计数在增」和「画面新鲜(mtime≤5s)」两项全部通过，
    #    自检因此报「可显示」。但落盘的永远是同一张旧图，mtime 只是「文件被重写」，
    #    不是「内容变了」。md5 是唯一能区分「在写」与「写的是新东西」的判据。
    #    取不到新 STAT 行（两次采样同一条）时不下结论，避免 5 秒采样周期内误判冻结。
    MR_MD5=none
    MR_TICK=-1
    MR_MD5F=-1
    # v3.2 取帧能力与产出计数：
    # ver  = 取帧脚本自报的能力指纹（STAT 行 ver=），是判断「脚本有没有内容指纹能力」的唯一依据；
    # n    = 累计落帧数；wait = 等待链头累计；rescan = 重定位累计；fail = 落帧失败累计。
    # n=0 且 wait 很大 → 上游 ECluster 一直没有可推进的新记录，不是写盘失败。
    MR_VER=none
    MR_N=-1
    MR_WAIT=-1
    MR_FAIL=-1
    MR_RESCAN=-1
    if [ -f "$_rhlog" ]; then
        _rvr=$(sed -n 's/^.* ver=\([0-9][0-9]*\) .*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rvr" in
        ''|*[!0-9]*) MR_VER=none ;;
        *) MR_VER=$_rvr ;;
        esac
        _rn=$(sed -n 's/^.* s n=\([0-9][0-9]*\) .*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rn" in
        ''|*[!0-9]*) MR_N=-1 ;;
        *) MR_N=$_rn ;;
        esac
        _rw=$(sed -n 's/^.* wait=\([0-9][0-9]*\) .*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rw" in
        ''|*[!0-9]*) MR_WAIT=-1 ;;
        *) MR_WAIT=$_rw ;;
        esac
        _rf=$(sed -n 's/^.* fail=\([0-9][0-9]*\) .*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rf" in
        ''|*[!0-9]*) MR_FAIL=-1 ;;
        *) MR_FAIL=$_rf ;;
        esac
        _rr=$(sed -n 's/^.* rescan=\([0-9][0-9]*\) .*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rr" in
        ''|*[!0-9]*) MR_RESCAN=-1 ;;
        *) MR_RESCAN=$_rr ;;
        esac
        _rmd=$(sed -n 's/^.*STAT .*md5=\([0-9a-f][0-9a-f]*\).*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rmd" in
        ''|*[!0-9a-f]*) MR_MD5=none ;;
        *) MR_MD5=$_rmd ;;
        esac
        _rti=$(sed -n 's/^.*STAT .*tick=\([0-9][0-9]*\).*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rti" in
        ''|*[!0-9]*) MR_TICK=-1 ;;
        *) MR_TICK=$_rti ;;
        esac
        # 用 STAT 的 t=（运行秒数）作为「是否出现了新一次采样」的标记。
        # 正则必须锚在 "STAT t=<数字> s n=" 上：行内 wait= 也含 "t=" 片段，
        # 用宽松的 ".*t=" 一旦遇到 wait= 后面的值刚好是数字，就会把等待计数当成运行秒数。
        _rst=$(sed -n 's/^.*STAT t=\([0-9][0-9]*\) s n=.*/\1/p' "$_rhlog" 2>/dev/null | tail -1)
        case "$_rst" in
        ''|*[!0-9]*) _rst=-1 ;;
        esac
        _pkey=$(cat "$RUND/mm.stat" 2>/dev/null)
        _pfz=$(cat "$RUND/mm.frz" 2>/dev/null)
        case "$_pfz" in
        ''|*[!0-9]*) _pfz=0 ;;
        esac
        _newfz=0
        if [ -n "$_pkey" ]; then
            _pt=${_pkey%%|*}
            _pm=${_pkey#*|}
            if [ "$_rst" != "$_pt" ] && [ "$MR_MD5" != "none" ]; then
                if [ "$_pm" = "$MR_MD5" ]; then
                    _newfz=$((_pfz + 1))
                    # 单次相同不定性：地图上可能有真静止的区域（停车、无动画），
                    # 连续 2 次采样内容都不变才判冻结，避免把静止画面误报成故障。
                    if [ "$_newfz" -ge 2 ]; then
                        MR_MD5F=0
                    else
                        MR_MD5F=-1
                    fi
                else
                    MR_MD5F=1
                fi
            fi
        fi
        if [ "$MR_MD5" != "none" ]; then
            mkdir -p "$RUND" 2>/dev/null
            printf '%s|%s' "$_rst" "$MR_MD5" > "$RUND/mm.stat" 2>/dev/null
            printf '%s' "$_newfz" > "$RUND/mm.frz" 2>/dev/null
        fi
    fi
    # 4) 画面新鲜度：cur.jpg 的 mtime 年龄。仅作描述字段，不再单独作为健康依据。
    MR_AGE=$(age_of "$_rcur")
    # 5) 合成判定：守护锁活 → mmhttp5 进程活 → 帧文件合法 → 画面内容真的在变
    _rlk=$(mmboot_lock)
    case "$_rlk" in
    ''|none|stale)
        MR_WHY=boot_dead
        return
        ;;
    esac
    _rgp=$(mm_proc_pid mmhttp5.sh)
    if [ "$_rgp" = "none" ]; then
        MR_WHY=grab_dead
        return
    fi
    if [ "$MR_BASE" != "ok" ]; then
        MR_WHY=base_bad
        return
    fi
    if [ "$MR_MD5" != "none" ]; then
        # 内容级主通道（v36）：md5 不变 = 画面冻结，与 n、mtime 是否好看无关。
        case "$MR_MD5F" in
        0)
            MR_WHY=frame_frozen
            return
            ;;
        1)
            MR_LIVE=1
            MR_WHY=ok
            return
            ;;
        esac
        # 没有可比基线（首次采样 / 采样尚未推进）：不能凭 n 涨就判活——
        # 冻结时 n 同样在涨（把同一张旧图重写一遍也算一次落帧），所以这里只区分两种情况：
        # 能比但两个 STAT 之间 n 明确没涨 -> push_stalled；压根没法比 -> pending（不下结论）。
        if [ "$MR_DELTA" -ge 1 ]; then
            MR_LIVE=1
            MR_WHY=ok
            return
        fi
        if [ "$MR_DELTA" -eq 0 ]; then
            MR_WHY=push_stalled
            return
        fi
        MR_WHY=pending
        return
    fi
    # 取帧脚本为旧版、不提供 md5：退回计数级判据。降级本身通过 mm_md5=none 显式暴露给 App 侧，
    # 由 App 提示「无法确认画面是否冻结」，不允许这里悄悄当成健康。
    if [ "$MR_DELTA" -ge 1 ]; then
        MR_LIVE=1
        MR_WHY=ok
        return
    fi
    if [ "$MR_DELTA" -eq 0 ]; then
        MR_WHY=push_stalled
        return
    fi
    MR_WHY=pending
}

do_status() {
    run_state
    _peer=$(cat "$SRDIR/port" 2>/dev/null)
    [ -n "$_peer" ] || _peer=$(cfg PEER 172.20.1.45)
    _port=$(cfg PORT 7000)
    _per=$(cfg SRPER 30)
    _mmport=$(cfg MMPORT 9999)
    _sp=$(pid_of sr)
    _mp=$(pid_of mm)
    # SR 进程实况（beta12）：文件在 ≠ 在跑，完整部署要把「文件齐」和「进程活」分别说清
    _srrun=stopped
    [ "$_sp" != "0" ] && kill -0 "$_sp" 2>/dev/null && _srrun=running

    _nice=none
    if [ "$_sp" != "0" ] && [ -f "/proc/$_sp/stat" ]; then
        _nice=$(awk '{print $19}' "/proc/$_sp/stat" 2>/dev/null)
        case "$_nice" in ''|*[!0-9]*) _nice=none ;; esac
    fi

    _bad=""
    # SR 语法检查：脚本类（.sh/.awk）逐件过语法，二进制 srfwd 跳过
    for _f in $SR_REQ; do
        [ -f "$SRDIR/$_f" ] || continue
        case "$_f" in
        *.sh|*.awk) syn "$SRDIR/$_f" || _bad="sr" ;;
        esac
    done
    if ! syn "$PROBE/mmboot.sh"; then
        if [ -n "$_bad" ]; then _bad="sr_mm"; else _bad="mm"; fi
    fi
    if [ -z "$_bad" ]; then _syn=ok; else _syn="bad:$_bad"; fi

    _ab=$(autoboot_count)
    # SR 就位件数（1=取数内核齐全）与全版本残留数（0=12 件全清），供 App 侧部署/移除判定
    _srreq=$(sr_req_count)
    _srfiles=$(sr_left_count)
    _srleft=$(sr_left_list)
    [ "$_srfiles" = "0" ] && _srclean=1 || _srclean=0
    # v36：运行态细分先算，grab/boot 由真实进程给出，不再两个字段抄同一个 mmpid
    _mmrun=0
    _mlk=$(mmboot_lock)
    case "$_mlk" in ''|none|stale) ;; *) _mmrun=1 ;; esac
    _mgrab=$(mm_proc_pid mmhttp5.sh)
    _mbootline=$(mmboot_lastline)
    mm_runtime
    # grab/boot 为 App 侧兼容字段：grab=取帧进程真实 pid（mmgrab.sh），boot=守护锁真实 pid。
    # beta15 及以前两者都直接取 mmpid，mmgrab 已退出也报「取帧存活」，是地图假阳性根源之一。
    _grab=none
    [ "$_mgrab" != "none" ] && _grab=$_mgrab
    _boot=none
    [ "$_mmrun" = "1" ] && _boot=$_mlk
    _age=none
    # age = 取数新鲜度：车友方案 srfwd 持续写 /data/sr/log/srfwd.log；无该文件时回落小地图 live.jpg
    _agef="$LOGD/live.jpg"
    [ -f "$SR_LOG/srfwd.log" ] && _agef="$SR_LOG/srfwd.log"
    if [ -f "$_agef" ]; then
        _age=$(age_of "$_agef")
    fi
    # push 字段口径（v36）：不再是 push.log 的「行数」——v32 时代 NOBASE/RELOC 失败行
    # 同样刷行数，界面就会把「日志在长」误读成「推流在走」。改为 mmgrab 真实 PUSH 计数 c。
    _push=$MR_PUSH
    say "ok=1 cmd=status sr=$_sr srpid=$_sp mm=$_mm mmpid=$_mp mm_alive=$_mmrun mm_grab=$_mgrab mm_lock=$_mlk mm_bootlog=$_mbootline grab=$_grab boot=$_boot age=$_age push=$_push peer=$_peer port=$_port srper=$_per mmport=$_mmport nice=$_nice base=$(base_state) syntax=$_syn autoboot=$_ab sr_req=$_srreq sr_files=$_srfiles sr_total=$SR_WIPE_CNT sr_clean=$_srclean sr_left=$_srleft sr_cnt=$SR_CNT sr_mode=$(sr_mode_now) sr_state=$(sr_state) sr_run=$_srrun sr_detail=$(sr_left_detail) mm_state=$(mm_state) mm_files=$(mm_left_count) mm_left=$(mm_left_list) mm_proc=$(mm_proc_count) mm_residue=$(mm_residue_count) mm_leftall=$(mm_residue_list) mm_live=$MR_LIVE mm_why=$MR_WHY mm_delta=$MR_DELTA mm_push=$MR_PUSH mm_md5=$MR_MD5 mm_md5chg=$MR_MD5F mm_ver=$MR_VER mm_n=$MR_N mm_wait=$MR_WAIT mm_fail=$MR_FAIL mm_rescan=$MR_RESCAN mm_tick=$MR_TICK mm_age=$MR_AGE mm_base=$MR_BASE mm_frame=$MR_FRAME mm_boot=$(mmboot_lastline) mm_hint=$MR_WHY"
}

do_restore() {
    _what=$1
    _mmstop=1
    rotate
    if ! lock; then
        say "ok=0 cmd=restore-$_what err=busy"
        exit 1
    fi

    if [ "$_what" = "sr" ]; then
        stop_one sr
        # v2.2.25-beta11：清理口径 = 全版本 SR 文件并集 12 件（/data/sr 11 件 + probe 12 件）
        # + 运行时件。只有 12 件全部不存在才算清干净（与自检同一份清单）。
        for _f in $SR_GRP; do
            rm -f "$SRDIR/$_f" 2>/dev/null
        done
        rm -f "$SRDIR/port" "$SRDIR/srmon.on" "$SRDIR/srmon.off" \
              "$SRDIR/mode" "$SRDIR/srmode" \
              "$SRDIR/.dbus_env" "$SRDIR/.wtest" "$SRDIR/srfwd.pid" \
              "$SRDIR/srfwd_sh.pid" "$SRDIR/srwatch.pid" "$SRDIR/srmon.pid" 2>/dev/null
        if [ -d "$SR_LOG" ]; then
            for _f in "$SR_LOG"/*; do
                [ -f "$_f" ] && rm -f "$_f" 2>/dev/null
            done
            rmdir "$SR_LOG" 2>/dev/null
        fi
        rmdir "$SRDIR" 2>/dev/null
        # 老方案（beta6 及以前）遗留：probe 下同名件 + link.conf
        for _f in $LEGACY_SR; do
            rm -f "$PROBE/$_f" 2>/dev/null
        done
        rm -f "$CONF" 2>/dev/null
        # 历史遗留：v1.2 前投送过的自启脚本与 boot_extra，存量机仍要清掉
        rm -f "$PROBE/srboot.sh" "$PROBE/srbootinstall.sh" \
              "$PROBE/srbootuninstall.sh" 2>/dev/null
        rm -f "$D/sr/srboot.sh" "$D/sr/boot_extra.sh" "$D/sr/boot_extra.sh.disabled" \
              "$D/sr/srboot.sh.disabled" "$RUND/sr.pid" 2>/dev/null
        rm -f "$D/log/sr.out" 2>/dev/null
    else
        # v1.4：先停进程、再删文件。顺序反过来的后果是：进程持有已删 inode 继续写
        # base.txt / live.jpg / push.log，日志与帧文件被 rm 后立刻由进程重新创建，
        # 现场表现为「清完又冒出来、怎么都清不干净」。
        stop_one mm || _mmstop=0
        # 新链路件 + 旧链路件一并删除（HTTP 方案不与 TCP 推流并存）
        rm -f "$PROBE/mmhttp5.sh" "$PROBE/mmboot.sh" "$PROBE/mminstall.sh" \
              "$PROBE/mmconf" "$PROBE/boot_extra.sh" 2>/dev/null
        rm -f "$PROBE/mmgrab.sh" "$PROBE/mmframe.sh" "$PROBE/mmstream.sh" 2>/dev/null
        rm -f "$RUND/mm.pid" "$RUND/mm.push" 2>/dev/null
        rm -f "$D/log/mm.out" "$D/log/mmboot.pid" \
              "$D/log/mmhttp5.log" "$D/log/mmboot.log" "$D/log/mmhttp5.out.log" 2>/dev/null
        rm -f "$D/log/base.txt" "$D/log/live.jpg" "$D/log/push.log" "$D/log/mmgrab.out.log" 2>/dev/null
        # v1.4 补齐：落帧状态目录与统计快照，旧实现漏删，残留会让下一次部署直接吃到旧基线
        rm -f "$D/log/mm.stat" "$D/log/mm_state" "$D/log/mmhttp5.stat" 2>/dev/null
        rm -rf /tmp/mm_state 2>/dev/null
        rm -rf "$D/log/www" 2>/dev/null
    fi

    _rc=$(cut_rc)
    _boot=$(cut_p7boot)
    _be=$(cut_boot_extra)
    _sb=$(cut_srboot_entry)
    unlock

    _left=$(autoboot_count)
    # 清理完成标准（v2.2.25-beta11）：全版本 12 件在两个目录（23 个文件位）全部不存在（srleft=0）
    _srl=$(sr_left_count)
    _srl_list=$(sr_left_list)
    autoboot_note "$_rc" "$_boot" "$_be" "$_sb"
    run_state
    # v1.4：地图侧清理完成标准 = 进程 0 且 文件 0，二者缺一即 ok=0。
    # 旧实现无条件 ok=1，于是「进程没杀干净」在前端永远显示移除成功，
    # 这正是「移除后旧进程还在跑、下次部署对不上」的直接成因。
    _mmpc=$(mm_proc_count)
    _mmfl=$(mm_left_count)
    _mmll=$(mm_left_list)
    # v1.4：清理判据用 mm_residue（含旧链路三件、旧日志、帧目录、状态目录），
    # 不能只用 mm_left_count（那只数新链路 3 件）——否则旧链路文件与旧帧目录全留着也报清干净。
    _mmrs=$(mm_residue_count)
    _mmrsl=$(mm_residue_list)
    if [ "$_what" = "mm" ]; then
        if [ "$_mmstop" = "0" ] || [ "$_mmpc" != "0" ] || [ "$_mmfl" != "0" ] || [ "$_mmrs" != "0" ]; then
            say "ok=0 cmd=restore-mm err=mm_not_clean mm_proc=$_mmpc mm_files=$_mmfl mm_left=$_mmll mm_residue=$_mmrs mm_leftall=$_mmrsl mm_state=$(mm_state) left=$_left rc=$_rc p7boot=$_boot be=$_be srboot=$_sb"
            exit 1
        fi
    fi
    say "ok=1 cmd=restore-$_what sr=$_sr mm=$_mm rc=$_rc p7boot=$_boot be=$_be srboot=$_sb left=$_left srleft=$_srl sr_total=$SR_WIPE_CNT sr_left=$_srl_list note=$_note sr_cnt=$SR_CNT sr_mode=$(sr_mode_now) sr_state=$(sr_state) sr_detail=$(sr_left_detail) mm_state=$(mm_state) mm_files=$_mmfl mm_left=$_mmll mm_proc=$_mmpc mm_residue=$_mmrs mm_leftall=$_mmrsl"
}

# 自启残留复核：只影响 note 文本，不改变 ok（不阻塞一键还原）
autoboot_note() {
    _note=none
    case "$1" in RC_RO*) _note=rc_ro ;; RC_*FAIL*) _note=rc_fail ;; esac
    case "$2" in BOOT_STRUCT_MISMATCH*) _note=struct_mismatch ;; BOOT_*FAIL*) _note=boot_fail ;; esac
    case "$3" in BE_FAIL*) _note=be_fail ;; esac
    case "$4" in SB_FAIL*) _note=sb_fail ;; esac
}

# 投送后校验（v2.2.25-beta11 双口径）：部署态以取数内核 1 件（srfwd 且 +x）为唯一判定依据，
# port / 运行进程只作提示；beta7 的车友启动体系件、beta8 的 srfwd.sh 一律不进部署判定。
# 清理态以「全版本 SR 文件并集 12 件」为判定依据：/data/sr 11 件 + probe 12 件全不存在才 sr_clean=1。
# 链路自检：分别判定 SR 取数链路与地图链路的实际部署状态。
# 单行 KV：sr=ok|part|none + sr_miss=<缺失项短名,> + sr_clean=0|1 + sr_left_cnt=<残留件数>
#           + sr_left=<残留件名,|none，p: 前缀=probe 目录遗留>
#           mm=ok|part|none + mm_miss=<缺失项短名,>
# 附加字段 conf/srfwd/srwatch/pver/mmconf/syntax 只做提示，不参与 SR 完整性判定。
do_verify() {
    _syn=ok
    _srmiss=""
    _mmm=""
    _src=0
    # v2.2.30：区分「文件不在」与「文件在但不可执行」。原来 _src 只统计「在且可执行」，
    # srfwd 丢了 +x 时 _src=0 会掉进 else 分支被判成 none（不存在），自检于是报「未部署」，
    # 用户按提示重投才发现文件本来就在——判定与现场不符。用 _srpart 单独记这种情况。
    _srpart=0
    _mmc=0
    # SR 链路（取数内核 1 件，唯一判定依据）：srfwd 二进制（方案 B 不再投 srfwd.sh）。
    #   srfwd 内部用 godbus 直连并推流，不走 srstream.sh → srframe.sh → srparse.awk 那条链。
    #   二进制只判存在与可执行位（+x），不再做 sh -n 语法校验。
    for _f in $SR_REQ; do
        _p="$SRDIR/$_f"
        _n=${_f%%.*}
        if [ ! -f "$_p" ]; then
            _srmiss="${_srmiss}${_n},"
        elif [ ! -x "$_p" ]; then
            _srmiss="${_srmiss}${_n}_nox,"
            _srpart=1
        else
            _src=$((_src + 1))
        fi
    done
    # 地图链路（HTTP 拉流）：mmhttp5 / mmboot；旧链路三件由 mm_state 的 legacy 判定单独管
    for _f in "$PROBE/mmhttp5.sh" "$PROBE/mmboot.sh"; do
        _n=$(basename "$_f")
        _n=${_n%.sh}
        if [ ! -f "$_f" ]; then
            _mmm="${_mmm}${_n},"
        elif ! syn "$_f"; then
            _syn=bad
            _mmm="${_mmm}${_n}_syntax,"
        else
            _mmc=$((_mmc + 1))
        fi
    done
    # 附加件只做提示，一律不进 SR 判定：link.conf 与车友方案的 port / srmon.on / 运行进程
    [ -f "$CONF" ] && _conf=1 || _conf=0
    # 清理态判定（v2.2.25-beta11）：全版本 12 件在 /data/sr 与 probe 两目录全不存在才算出干净。
    # sr_clean=1 表示 SR 组件已彻底清空；sr_left 给出仍残留的件名，便于直接定位漏清项。
    _srwl=$(sr_left_count)
    _srlist=$(sr_left_list)
    [ "$_srwl" = "0" ] && _swc=1 || _swc=0
    [ -f "$SRDIR/port" ] && _fwd=1 || _fwd=0
    [ -f "$SRDIR/srmon.on" ] && _watch=1 || _watch=0
    [ "$(sr_alive_pid)" != "0" ] && _pver=1 || _pver=0
    [ -f "$PROBE/mmconf" ] && _mmcm=1 || _mmcm=0
    # 地图链路的 mmconf 是运行依赖，仍计入地图缺失项；SR 侧附加件不计入 sr_miss
    [ "$_mmcm" = "1" ] || _mmm="${_mmm}mmconf,"
    # SR 完整性判定（取数内核 1 件）：srfwd 在且可执行=ok；不在=none；在但不可执行=part
    if [ "$_src" = "$SR_CNT" ] && [ -z "$_srmiss" ]; then
        _sr=ok
    elif [ "$_src" = "0" ] && [ "$_srpart" = "0" ]; then
        _sr=none
    else
        _sr=part
    fi
    # v36 口径修正：旧代码写死 _mmc=4，那是 TCP 推流时代（mmgrab/mmframe/mmstream/mmboot 四件
    # + mmconf）的遗留。HTTP 拉流方案只投 2 件（mmhttp5.sh / mmboot.sh）+ mmconf，
    # 上面那个循环也只遍历 2 项，_mmc 上限就是 2。写死 4 的后果是：
    # 不论现场部署得多完整，自检恒判 mm=part / mm_hint=miss_file，界面永远说「不完整」。
    if [ "$_mmc" = "2" ] && [ "$_mmcm" = "1" ] && [ -z "$_mmm" ]; then
        _mm=ok
    elif [ "$_mmc" = "0" ] && [ "$_mmcm" = "0" ]; then
        _mm=none
    else
        _mm=part
    fi
    # mm=ok 只代表「投送齐 + mmconf 在」，不代表地图能显示。
    # v36 可显示性由 mm_runtime 合成，顺序为：守护锁活 → mmhttp5 进程活 → 帧文件合法（尺寸/JPEG）
    # → 画面内容真的在变（STAT 的 md5 与上次不同）。最后一环是本次「画面冻结」故障新增的：
    # 只看 n 增长和 cur.jpg mtime 的话，反复重写同一张旧图也全部判活，正是现场假阳性来源。
    # 任一环不成立都把原因写进 mm_why / mm_hint，界面据此显示具体故障而非笼统「完整」。
    mm_runtime
    # SR 运行态（v36）：文件齐 ≠ 在跑。自检必须把「部署齐不齐」（sr=ok|part|none）与
    # 「取数进程活不活」（sr_run=running|stopped）分开说清，两者同时成立才算 SR 链路真可用。
    # 旧 verify 只回 sr_miss 与一堆附加件存在位，界面拿到 sr=ok 也不知道取数到底跑没跑。
    # v2.2.30：运行态必须与 status 的 sr= 同源，统一用 sr_alive_pid（只认 argv[0]=/data/sr/srfwd）。
    # 原用 pid_of sr 会把 pidfile 里残留的 srwatch/srmon/srboot 进程也算成「SR 在跑」，
    # 自检于是报 sr_run=running 而实际取数内核没起，前端据此说「SR 正常」，正是假阳性来源。
    _srpid=$(sr_alive_pid)
    case "$_srpid" in
    ''|0) _srrun=stopped ;;
    *) _srrun=running ;;
    esac
    case "$_sr" in
    none) _srrun=absent ;;
    esac
    _srpeer=$(cat "$SRDIR/port" 2>/dev/null)
    [ -n "$_srpeer" ] || _srpeer=$(cfg PEER 172.20.1.45)
    _mlk=$(mmboot_lock)
    _mmrun=0
    case "$_mlk" in ''|none|stale) ;; *) _mmrun=1 ;; esac
    _mgrab=$(mm_proc_pid mmhttp5.sh)
    _mpush=$MR_PUSH
    _mage=$MR_AGE
    _mbase=$MR_BASE
    _mwhy=$MR_WHY
    _mlive=$MR_LIVE
    if [ "$_mm" = "none" ]; then
        _mlive=0
        _mwhy=no_file
    elif [ "$_mm" = "part" ]; then
        _mlive=0
        _mwhy=miss_file
    fi
    [ "$_mlive" = "1" ] && _mhint=none || _mhint=$_mwhy
    # v36：一次自检必须把 SR 与地图两边的状况都说全，字段固定为——
    #   SR  ：sr（部署齐否）/ sr_miss / sr_run（取数在跑否）/ sr_pid / sr_peer（目标地址）/ sr_state
    #   地图：mm（部署齐否）/ mm_miss / mm_run（守护在跑否）/ mm_grab（取帧进程）/ mm_live（能否显示）
    #         / mm_why + mm_hint（不能显示的具体原因）/ mm_push + mm_delta（落帧计数与增量）
    #         / mm_md5 + mm_md5chg（内容指纹与是否在变）/ mm_frame + mm_age（帧字节数与年龄）
    say "ok=1 cmd=verify sr=$_sr sr_miss=$_srmiss sr_run=$_srrun sr_pid=$_srpid sr_peer=$_srpeer sr_left_cnt=$_srwl sr_total=$SR_WIPE_CNT sr_clean=$_swc sr_left=$_srlist mm=$_mm mm_miss=$_mmm conf=$_conf mmconf=$_mmcm srfwd=$_fwd srwatch=$_watch pver=$_pver syntax=$_syn sr_cnt=$SR_CNT sr_mode=$(sr_mode_now) sr_state=$(sr_state) sr_detail=$(sr_left_detail) mm_state=$(mm_state) mm_files=$(mm_left_count) mm_left=$(mm_left_list) mm_run=$_mmrun mm_grab=$_mgrab mm_lock=$_mlk mm_push=$_mpush mm_delta=$MR_DELTA mm_md5=$MR_MD5 mm_tick=$MR_TICK mm_md5chg=$MR_MD5F mm_frame=$MR_FRAME mm_age=$_mage mm_base=$_mbase mm_boot=$(mmboot_lastline) mm_hint=$_mhint mm_live=$_mlive mm_why=$_mwhy"
}

# ---------------------- 30510 管理通道端口健康检测（beta12）---------------------
# 目的：判 30510 是「正常」「卡死」还是「未监听」。光测 TCP 能不能连上不够——
# 30510 卡死的典型现场是端口还在 LISTEN、连接也能建立，但 daemon 不再读 socket，
# 于是内核表里出现：Recv-Q 积压（收到的字节没人取）、SYN_RECV 半开堆积（accept 队列满）、
# ESTABLISHED 只增不减（连接泄漏）。这里直接读 /proc/net/tcp{,6} 的原始计数来判。
# 本脚本能被 30510 执行，说明通道至少还没死透，所以本检测的价值是区分
# 「能应答但已卡顿(heavy)」与「真卡死(stuck)」与「端口没起(dead)」。
do_port() {
    _ls=0
    _est=0
    _syn=0
    _tw=0
    _rxq=0
    for _tf in /proc/net/tcp /proc/net/tcp6; do
        [ -r "$_tf" ] || continue
        while read -r _sl _loc _rem _st _q _rest; do
            case "$_st" in
            ''|sl) continue ;;
            esac
            case "$_loc" in
            *:772E|*:772e) ;;
            *) continue ;;
            esac
            case "$_st" in
            0A|0a) _ls=$((_ls + 1)) ;;
            01) _est=$((_est + 1)) ;;
            03) _syn=$((_syn + 1)) ;;
            06) _tw=$((_tw + 1)) ;;
            esac
            _rxh=${_q#*:}
            _rxv=$(printf '%d' "0x$_rxh" 2>/dev/null)
            case "$_rxv" in ''|*[!0-9]*) _rxv=0 ;; esac
            _rxq=$((_rxq + _rxv))
        done < "$_tf"
    done
    _pv=ok
    if [ "$_ls" = "0" ]; then
        _pv=dead
    elif [ "$_rxq" -gt 4096 ] || [ "$_syn" -ge 5 ]; then
        _pv=stuck
    elif [ "$_est" -ge 24 ]; then
        _pv=heavy
    fi
    say "ok=1 cmd=port port=30510 listen=$_ls est=$_est syn=$_syn tw=$_tw rxq=$_rxq verdict=$_pv"
}

# ------------------------------ 诊断（beta4）--------------------------------
# 一条短命令把「为什么没起来」的证据一次性带回：pidfile / 进程存活 / 脚本语法 /
# 缺件 / mm.out 字节 / mmboot.log 末行 / 锁。全程只读，不改状态。
do_diag() {
    _sp=$(pid_of sr)
    _mp=$(pid_of mm)
    _sa=0
    [ "$_sp" != "0" ] && kill -0 "$_sp" 2>/dev/null && _sa=1
    _ma=0
    [ "$_mp" != "0" ] && kill -0 "$_mp" 2>/dev/null && _ma=1

    _miss=""
    for _f in "$PROBE/mmhttp5.sh" "$PROBE/mmboot.sh" "$PROBE/mmconf"; do
        [ -f "$_f" ] || _miss="$_miss ${_f##*/}"
    done
    [ -z "$_miss" ] && _miss=none

    _sb=""
    sh -n "$PROBE/mmboot.sh" 2>/dev/null || _sb=mmboot
    if ! sh -n "$PROBE/mmhttp5.sh" 2>/dev/null; then
        if [ -n "$_sb" ]; then _sb="$_sb,mmhttp5"; else _sb=mmhttp5; fi
    fi
    [ -z "$_sb" ] && _sb=ok

    _out=0
    [ -f "$LOGD/mm.out" ] && _out=$(wc -c < "$LOGD/mm.out" 2>/dev/null)
    case "$_out" in ''|*[!0-9]*) _out=0 ;; esac

    _blog=none
    if [ -f "$LOGD/mmboot.log" ]; then
        _blog=$(tail -1 "$LOGD/mmboot.log" 2>/dev/null | tr -d '\r\t' | cut -c1-48)
        [ -z "$_blog" ] && _blog=empty
    fi
    # 单行 KV 约束：把可能含空格的字段压成不含空格
    _blog=$(printf '%s' "$_blog" | tr ' ' '_')

    _lock=none
    if lock; then
        unlock
    else
        _lock=p7setup
    fi

    say "ok=1 cmd=diag srpid=$_sp sralive=$_sa mmpid=$_mp mmalive=$_ma syn=$_sb miss=$_miss mmout=$_out mmbootlog=$_blog lock=$_lock"
}

# ------------------------------ 入口 ---------------------------------------

case "$1" in
s|start) do_start ;;
t|stop) do_stop ;;
s1|start-sr) do_start_one sr ;;
# B13：s3 为「显式经 srboot.sh 拉起 SR」的语义别名（start_one sr 内部已统一走 srboot.sh）
s3|start-fw) do_start_one sr ;;
s2|start-mm) do_start_one mm ;;
t1|stop-sr) do_stop_one sr ;;
t2|stop-mm) do_stop_one mm ;;
u|status) do_status ;;
# B13：u2 为 v1.10.115 口径状态别名（字段与 u 完全一致，含 sr_cnt/sr_mode/sr_left_cnt/sr_total/sr_clean）
u2|status115) do_status ;;
rs|restore-sr) do_restore sr ;;
rm|restore-mm) do_restore mm ;;
ca|cut-autoboot) do_cut ;;
v|verify) do_verify ;;
d|diag) do_diag ;;
p|port) do_port ;;
*)
    echo "usage: p7setup.sh {start|stop|status|restore-sr|restore-mm|cut-autoboot|verify|diag|port}"
    exit 2
    ;;
esac
exit 0
