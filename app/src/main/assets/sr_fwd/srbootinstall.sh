#!/bin/sh
# srbootinstall.sh —— 装开机自启（幂等，只追加、不重写）
#
# 顺序遵循《P7Show SR 实现技术文档》2.4：
#   1) 首选往仪表既有的 /data/p7assist/p7boot.sh 原地追加一行（唯一允许的写入动作）；
#   2) 只有该文件不存在时（仪表助手没装），才退到 /etc/rc.d/rc.local 追加一行，
#      让 SR 有独立自启入口。
#
# 追加行写成「一条自带注释的完整行」，grep 路径即可定位和删除：
#   [ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh &  # 车机SR 开机自启（勿删）
#
# 由车机通过 30510 执行；30510 不通时由 App 侧从 FTP 读原文追加（失败回滚）。
LINE='[ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh &  # 车机SR 开机自启（勿删）'
RC=/etc/rc.d/rc.local
PB=/data/p7assist/p7boot.sh
KEY='/data/sr/srboot.sh'

chmod 755 /data/sr/srparse.awk /data/sr/srframe.sh /data/sr/srstream.sh \
          /data/sr/srboot.sh /data/sr/srwatch.sh \
          /data/sr/srbootinstall.sh /data/sr/srbootuninstall.sh 2>/dev/null

# 文件末尾没有换行时先补一个，避免新行拼到上一条命令后面
ensure_nl() {
    f="$1"
    [ -s "$f" ] || return 0
    if [ -n "$(tail -c 1 "$f" 2>/dev/null)" ]; then
        printf '\n' >> "$f"
    fi
}

append_line() {
    f="$1"
    if grep -q "$KEY" "$f" 2>/dev/null; then
        echo "$f: already installed"
        return 0
    fi
    cp -f "$f" "$f.bak.$(date +%s)" 2>/dev/null
    ensure_nl "$f"
    printf '%s\n' "$LINE" >> "$f"
    if grep -q "$KEY" "$f" 2>/dev/null; then
        echo "$f: appended"
        return 0
    fi
    echo "$f: append FAILED"
    return 1
}

# 1) p7boot.sh（文档指定路径）
if [ -f "$PB" ]; then
    append_line "$PB"
else
    echo "p7boot: not found (仪表助手未安装)"
fi

# 2) rc.local 兜底：仅当 p7boot.sh 不存在（没有别的自启链可寄生）
if [ ! -f "$PB" ] && [ -f "$RC" ]; then
    mount -o remount,rw / 2>/dev/null
    append_line "$RC"
    sync
    mount -o remount,ro / 2>/dev/null
fi

sync
echo "VERIFY: count=$(grep -c "$KEY" "$PB" 2>/dev/null)"
echo "SRINST_OK"
