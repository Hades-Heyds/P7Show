#!/bin/sh
# srbootuninstall.sh —— 卸开机自启（幂等）
# 只删自己那一行（按 /data/sr/srboot.sh 定位，含行尾注释一起删），
# 以及早期版本寄生在 /data/p7assist/probe/ 下的两行格式残留。
# 不碰仪表助手自己的 `p7assist/p7boot.sh` 启动行。
KEY='/data/sr/srboot.sh'
RC=/etc/rc.d/rc.local
PB=/data/p7assist/p7boot.sh

has_key() {
    grep -q "$KEY" "$1" 2>/dev/null && return 0
    grep -q '/probe/srboot.sh' "$1" 2>/dev/null && return 0
    return 1
}

drop_keys() {
    f="$1"
    [ -f "$f" ] || return 0
    if has_key "$f"; then
        grep -v "$KEY" "$f" 2>/dev/null | grep -v '/probe/srboot.sh' > "$f.srtmp" \
            && mv -f "$f.srtmp" "$f"
        echo "$f: cleaned"
    else
        echo "$f: nothing to do"
    fi
}

drop_legacy_mark() {
    f="$1"
    [ -f "$f" ] || return 0
    if grep -q 'SR 链路开机自启' "$f" 2>/dev/null; then
        grep -v 'SR 链路开机自启' "$f" > "$f.srtmp" && mv -f "$f.srtmp" "$f"
        echo "$f: legacy mark cleaned"
    fi
}

if [ -f "$RC" ]; then
    mount -o remount,rw / 2>/dev/null
    trap 'mount -o remount,ro / 2>/dev/null; sync' EXIT INT TERM
    drop_keys "$RC"
    drop_legacy_mark "$RC"
    # 删行同样可能把文件写成半行，校验不过就用 .srbak 回滚（备份里带我们的行，
    # 但完整的 rc.local 比"干净但坏掉"更重要，至少保证能开机）
    if ! sh -n "$RC" >/dev/null 2>&1; then
        echo "$RC: 语法校验失败"
        [ -f "$RC.srbak" ] && cp -f "$RC.srbak" "$RC" && echo "$RC: 已回滚到 .srbak"
    fi
    # 早期版本每次部署都留一个 rc.local.bak.<时间戳>，一并清掉
    rm -f "$RC".bak.[0-9]* 2>/dev/null
    sync
    mount -o remount,ro / 2>/dev/null
    trap - EXIT INT TERM
fi

# 其它可能的 rc 变体（个别固件把启动脚本放在 /etc/rc.local 或 /system/etc）：
# 存在且确实含我们的行才动，避免无谓的 remount。
for rf in /etc/rc.local /system/etc/rc.local; do
    [ -f "$rf" ] || continue
    has_key "$rf" || continue
    mount -o remount,rw / 2>/dev/null
    mount -o remount,rw /system 2>/dev/null
    drop_keys "$rf"
    drop_legacy_mark "$rf"
    sync
    mount -o remount,ro /system 2>/dev/null
    mount -o remount,ro / 2>/dev/null
done

drop_keys "$PB"
drop_legacy_mark "$PB"

# 安装时留下的整文件备份（固定名 .srbak），还原时一并清掉
for b in "$RC.srbak" "$PB.srbak"; do
    [ -f "$b" ] && rm -f "$b" && echo "$b: removed"
done
# 早期版本的时间戳备份（p7boot.sh.bak.<ts>）
rm -f "$PB".bak.[0-9]* 2>/dev/null

sync
# 校验要同时覆盖旧版的 probe 路径变体，否则 rc 会显示 0 但其实还留着旧行。
# 文件不存在时 grep -c 输出空并返回 2，这里补成 0，App 才能解析出确定值。
rc_n=$(grep -c -e "$KEY" -e "/probe/srboot.sh" "$RC" 2>/dev/null)
[ -n "$rc_n" ] || rc_n=0
pb_n=$(grep -c -e "$KEY" -e "/probe/srboot.sh" "$PB" 2>/dev/null)
[ -n "$pb_n" ] || pb_n=0
echo "VERIFY rc=$rc_n pb=$pb_n"
echo "SRUNINST_OK"
