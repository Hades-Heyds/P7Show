#!/bin/sh
# 幂等安装 SR 链路开机自启入口
# 只向 p7boot.sh 追加一行调用，绝不重写原文件
# 部署目录按脚本自身所在目录推导（候选降级后可能不在 /data/p7assist/probe）
SELF=$(cd "$(dirname "$0")" 2>/dev/null && pwd)
[ -z "$SELF" ] && SELF=$(dirname "$0")
P=$SELF
PB=${P7BOOT_SH:-/data/p7assist/p7boot.sh}
LOG=$P/log/boot.log
mkdir -p $P/log 2>/dev/null
# 标记用绝对路径，避免降级目录下 probe/ 前缀匹配不到
MARK="$P/srboot.sh"

log() { echo "$(date '+%F %T') [srbootinstall] $*" >> $LOG; }

if [ ! -f "$PB" ]; then
    log "错误：p7boot.sh 不存在（$PB）"
    echo "ERR: p7boot.sh not found"
    exit 1
fi

# --- 1. 备份（每次安装前都备份，文件名带时间戳）---
BAK=$PB.bak.$(date +%s)
cp -f $PB $BAK 2>/dev/null && log "已备份 $BAK"

# --- 2. 幂等追加 ---
if grep -q "$MARK" "$PB" 2>/dev/null; then
    log "自启入口已存在，跳过追加"
    echo "SKIP: already installed"
else
    # 追加行内写绝对路径（安装时已确定部署目录），两处 %s 均为 $MARK
    printf '\n# SR 链路开机自启（由 srbootinstall.sh 安装）\n[ -f %s ] && sh %s &\n' "$MARK" "$MARK" >> $PB 2>/dev/null || log "追加失败（p7boot.sh 不可写，可能需 root）"
    log "已尝试追加自启入口：$MARK"
    echo "OK: appended"
fi

# --- 3. 权限兜底 ---
chmod 755 $P/srparse.awk $P/srframe.sh $P/srstream.sh $P/srboot.sh $P/srbootinstall.sh $P/srwatch.sh 2>/dev/null
chmod 755 $PB 2>/dev/null

# --- 4. 同步到磁盘（防掉电丢失）---
sync 2>/dev/null || true

# --- 5. 回执校验 ---
CNT=$(grep -c "$MARK" "$PB" 2>/dev/null)
[ -z "$CNT" ] && CNT=0
log "校验：p7boot.sh 中自启行数量=$CNT"
echo "VERIFY: count=$CNT"
echo "MD5: $(md5sum $PB 2>/dev/null | awk '{print $1}')"
