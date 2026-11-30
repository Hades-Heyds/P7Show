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
    drop_keys "$RC"
    drop_legacy_mark "$RC"
    sync
    mount -o remount,ro / 2>/dev/null
fi

drop_keys "$PB"
drop_legacy_mark "$PB"

sync
echo "VERIFY rc=$(grep -c "$KEY" "$RC" 2>/dev/null) pb=$(grep -c "$KEY" "$PB" 2>/dev/null)"
echo "SRUNINST_OK"
