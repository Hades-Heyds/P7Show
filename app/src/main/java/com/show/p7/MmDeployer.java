package com.show.p7;

import android.content.Context;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * 仪表侧小地图脚本投送 / 真校验 / 真还原（FTP 2221 为主通道，30510 只在还原停进程时使用）。
 *
 * v2.2.15-mmsr 修复要点：
 *  1) deploy 在 /data/sr/srboot.sh 缺失时直接 ok=false（原实现只让 installBoot 返回 false，
 *     但 deploy 收尾仍把 ok 置 true，前端因此显示"已部署"——这是用户反馈的假成功）；
 *  2) 部署/探测统一走 validate()：文件存在 + SIZE + 与本地 asset 的 MD5 比对 + srboot.sh 内
 *     含 BOOT_MARK 拉起块，任一项不满足即 ok=false，并给出缺失项文字；
 *  3) installBoot 维护还原基准 sr/srboot.sh.mmbak（= 不含小地图块的 srboot.sh），
 *     已含块时不再覆盖备份（原实现无备份也照样跳过，导致还原无依据）；
 *  4) 新增 restore()：停进程（30510）→ 删脚本与运行态文件 → 用 .mmbak 回写 srboot.sh →
 *     逐项回读校验，任一步失败 ok=false 且 stage/message 指明失败环节；
 *  5) 与 SR 链路解耦：restore 只动小地图自己的 mmframe.sh/mmstream.sh/运行态文件，
 *     以及 srboot.sh 中由本模块写入的那一段，绝不整目录删除，SR 链路可继续工作。
 */
public final class MmDeployer {
    public static final String TAG = "MmDeployer";

    public static final String HOST = FtpChannel.DEFAULT_HOST;
    public static final int PORT = FtpChannel.DEFAULT_PORT;

    public static final String DIR = "sr";
    public static final String ABS_DIR = "/data/sr";
    public static final String SREBOOT = "sr/srboot.sh";
    public static final String SREBOOT_ABS = "/data/sr/srboot.sh";
    /** 还原基准：不含小地图拉起块的 srboot.sh 原文 */
    /** 仪表助手自启脚本（诊断/校验时回读） */
    public static final String P7BOOT = "p7assist/p7boot.sh";
    public static final String SREBOOT_BAK = "sr/srboot.sh.mmbak";
    /** 小地图拉起块标记（同时用于部署态判定） */
    public static final String BOOT_MARK = "minimap-sr-link";
    /** mmframe.sh 的抓帧状态目录（还原时一并清理） */
    public static final String STATE_DIR = "/tmp/mmf_state";
    public static final int RPC_TIMEOUT_MS = 25000;

    public static final String[] FILES = {"mmframe.sh", "mmstream.sh"};
    /** 运行态文件（相对 FTP 根 = /data） */
    public static final String[] RUNTIME = {
            "sr/mmstream.pid", "sr/mmstream.out", "sr/mmframe.err"
    };

    private static final Charset UTF8 = Charset.forName("UTF-8");

    /**
     * 追加进 srboot.sh 的小地图拉起块。
     * 不再依赖 srboot.sh 里的 log()（sr_probe/srboot.sh 没有 log 函数，旧块会报 log: not found）。
     */
    public static final String MM_BOOT_BLOCK =
            "\n# ---- 小地图推流（" + BOOT_MARK + "）----\n"
                    + "[ -f \"$DIR/mmframe.sh\" ] && [ -f \"$DIR/mmstream.sh\" ] && {\n"
                    + "  chmod 755 \"$DIR/mmframe.sh\" \"$DIR/mmstream.sh\" 2>/dev/null\n"
                    + "  [ -d \"$DIR/log\" ] || mkdir -p \"$DIR/log\" 2>/dev/null\n"
                    + "  RUNNING_MM=0\n"
                    + "  if [ -f \"$DIR/mmstream.pid\" ]; then\n"
                    + "    _mp=$(cat \"$DIR/mmstream.pid\" 2>/dev/null)\n"
                    + "    if [ -n \"$_mp\" ] && [ -r \"/proc/$_mp/cmdline\" ] && tr '\\0' ' ' < \"/proc/$_mp/cmdline\" 2>/dev/null | grep -q \"mmstream.sh\"; then RUNNING_MM=1; fi\n"
                    + "  fi\n"
                    + "  if [ \"$RUNNING_MM\" = \"0\" ]; then\n"
                    + "    for d in /proc/[0-9]*; do c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); case \"$c\" in *mmstream.sh*) RUNNING_MM=1;; esac; done\n"
                    + "  fi\n"
                    + "  if [ \"$RUNNING_MM\" = \"1\" ]; then\n"
                    + "    echo \"$(date +%F' '%T) mmstream already running, skip (" + BOOT_MARK + ")\" >> \"$DIR/log/boot.log\" 2>/dev/null\n"
                    + "  else\n"
                    + "    setsid sh \"$DIR/mmstream.sh\" \"${SR_PEER_IP:-172.20.1.45}\" \"${SR_PEER_PORT:-7000}\" \"${SR_PER_CONN:-0}\" 0 >> \"$DIR/log/mmstream.out\" 2>&1 < /dev/null &\n"
                    + "    echo $! > \"$DIR/mmstream.pid\"\n"
                    + "    echo \"$(date +%F' '%T) mmstream started pid=$! peer=${SR_PEER_IP:-172.20.1.45} (" + BOOT_MARK + ")\" >> \"$DIR/log/boot.log\" 2>/dev/null\n"
                    + "  fi\n"
                    + "}\n";

    private MmDeployer() {
    }

    /** 投送/校验结果。ok 只在"文件+MD5+自启块+进程"全部达标时为 true。 */
    public static final class Result {
        public boolean ok;
        public boolean accepted = true;
        public boolean bootInstalled;
        public boolean needsReboot = true;
        /** 失败环节：CHECK_SR / PUT / BOOT / VERIFY / STOP_PROC / DELETE / RESTORE_BOOT / EXCEPTION */
        public String stage = "";
        public String msg = "";
        public String localMd5 = "";
        public int filesOk;
        public int filesTotal = FILES.length;
        public boolean md5Ok;
        public boolean srbootPresent;
        public boolean bootBlockOk;
        public boolean bootBlockGone;
        public boolean fileGone;
        public boolean procAlive;
        public final List<String> missing = new ArrayList<String>();
        public final List<String> log = new ArrayList<String>();

        public void add(String line) {
            if (line == null) return;
            log.add(line);
            Log.i(TAG, line);
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(512);
            sb.append('{')
                    .append("\"ok\":").append(ok).append(',')
                    .append("\"accepted\":").append(accepted).append(',')
                    .append("\"needs_reboot\":").append(needsReboot).append(',')
                    .append("\"boot_installed\":").append(bootInstalled).append(',')
                    .append("\"local_md5\":").append(SrChejiDeployer.jsonEsc(localMd5)).append(',')
                    .append("\"stage\":").append(SrChejiDeployer.jsonEsc(stage)).append(',')
                    .append("\"msg\":").append(SrChejiDeployer.jsonEsc(msg)).append(',')
                    .append("\"files_ok\":").append(filesOk).append(',')
                    .append("\"files_total\":").append(filesTotal).append(',')
                    .append("\"md5_ok\":").append(md5Ok).append(',')
                    .append("\"srboot_present\":").append(srbootPresent).append(',')
                    .append("\"boot_block_ok\":").append(bootBlockOk).append(',')
                    .append("\"boot_block_gone\":").append(bootBlockGone).append(',')
                    .append("\"proc_alive\":").append(procAlive).append(',')
                    .append("\"missing\":[");
            for (int i = 0; i < missing.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(SrChejiDeployer.jsonEsc(missing.get(i)));
            }
            sb.append("],\"logs\":[");
            for (int i = 0; i < log.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(SrChejiDeployer.jsonEsc(log.get(i)));
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    /* ------------------------------------------------------------------ */
    /* 部署                                                                */
    /* ------------------------------------------------------------------ */

    public static Result deploy(Context ctx) {
        return deploy(ctx, HOST, PORT);
    }

    public static Result deploy(Context ctx, String host, int port) {
        long t0 = System.currentTimeMillis();
        Result r = new Result();
        FtpChannel ftp = new FtpChannel(host, port);
        try {
            ftp.open(6000);
            ftp.setDataTimeout(20000);
            r.add("· 连接 FTP " + host + ":" + port);
            try {
                ftp.mkd(DIR);
            } catch (Throwable t) {
                r.add("· MKD " + DIR + " 异常：" + t);
            }

            // 前置：srboot.sh 必须已存在（真实探测：SIZE → RETR；失败时附仪表目录清单与原始 FTP 应答）
            long bootSize = -1L;
            try {
                bootSize = ftp.size(SREBOOT);
            } catch (Throwable t) {
                r.add("· SIZE " + SREBOOT + " 异常：" + t + " ｜ 原始应答：" + trimResp(ftp.lastResponse()));
            }
            byte[] cur = null;
            if (bootSize > 0) {
                try {
                    cur = ftp.retr(SREBOOT);
                } catch (Throwable t) {
                    r.add("· RETR " + SREBOOT + " 失败：" + t + " ｜ 原始应答：" + trimResp(ftp.lastResponse()));
                }
            } else {
                r.add("· SIZE " + SREBOOT + " = " + bootSize + "（不存在或不可读），未发起 RETR"
                        + " ｜ 原始应答：" + trimResp(ftp.lastResponse()));
            }
            if (cur == null || cur.length == 0) {
                r.ok = false;
                r.stage = "CHECK_SR";
                r.srbootPresent = false;
                r.msg = "未检测到 " + SREBOOT_ABS + "（SIZE=" + bootSize + "）：SR 开机脚本缺失或不可读。"
                        + "下面是仪表当前的真实目录清单与逐文件 SIZE，可用于判断是 SR 文件被清掉、"
                        + "改名还是落在别的目录，而不是简单断言“SR 尚未部署”。";
                r.add("· 阻断：" + r.msg);
                r.add(dumpDirs(ftp));
                r.add("· 结果：ok=false（stage=CHECK_SR），未投送任何文件");
                return r;
            }
            r.srbootPresent = true;
            r.add("· SIZE " + SREBOOT + " = " + bootSize + "，读回 " + cur.length + " 字节");

            // 逐文件投送 + 立即回读比对
            StringBuilder md5s = new StringBuilder();
            for (String name : FILES) {
                byte[] data = readAsset(ctx, "mm/" + name);
                if (data == null || data.length == 0) {
                    r.ok = false;
                    r.stage = "PUT";
                    r.msg = "本地资源缺失：assets/mm/" + name;
                    r.add("· 阻断：" + r.msg);
                    return r;
                }
                String lm = FtpChannel.md5Hex(data);
                String remote = DIR + "/" + name;
                long sz;
                try {
                    sz = ftp.stor(remote, data);
                } catch (Throwable t) {
                    r.ok = false;
                    r.stage = "PUT";
                    r.msg = "投送 " + ABS_DIR + "/" + name + " 失败：" + t;
                    r.add("· " + r.msg);
                    return r;
                }
                byte[] back = null;
                try {
                    back = ftp.retr(remote);
                } catch (Throwable t) {
                    r.add("· RETR " + remote + " 异常：" + t);
                }
                String rm = back == null ? "" : FtpChannel.md5Hex(back);
                if (sz <= 0 || !lm.equalsIgnoreCase(rm)) {
                    r.ok = false;
                    r.stage = "PUT";
                    r.msg = "投送校验失败：" + ABS_DIR + "/" + name + " size=" + sz + " md5 本地=" + lm + " 远端=" + (rm.length() == 0 ? "-" : rm);
                    r.add("· " + r.msg);
                    return r;
                }
                if (md5s.length() > 0) md5s.append(',');
                md5s.append(name).append('=').append(lm);
                r.add("· 投送 " + ABS_DIR + "/" + name + " " + data.length + "B md5=" + lm + " 回读一致");
            }
            r.localMd5 = md5s.toString();

            // 自启块
            r.stage = "BOOT";
            if (!installBoot(ftp, r, cur)) {
                r.ok = false;
                r.stage = "BOOT";
                r.msg = "srboot.sh 小地图拉起块写入/校验失败（详见日志）";
                r.add("· 结果：ok=false（stage=BOOT）");
                return r;
            }

            // 严格复检
            r.stage = "VERIFY";
            String why = validate(ctx, ftp, r);
            if (why == null) {
                r.ok = true;
                r.msg = "部署校验通过：mmframe.sh/mmstream.sh 已就位（MD5 一致），srboot.sh 已含小地图拉起块；"
                        + "需重启仪表（整车下电再上电，或锁车休眠≥3 分钟）后由 srboot.sh 拉起";
                r.add("· 结果：ok=true");
            } else {
                r.ok = false;
                r.msg = "部署校验未通过：" + why;
                r.add("· 结果：ok=false（stage=VERIFY）：" + why);
            }
            return r;
        } catch (Throwable t) {
            r.ok = false;
            r.stage = "EXCEPTION";
            r.msg = "FTP 投送失败：" + t;
            r.add("· " + r.msg);
            return r;
        } finally {
            try {
                ftp.close();
            } catch (Throwable ignore) {
            }
            r.add("· 耗时 " + (System.currentTimeMillis() - t0) + " ms");
        }
    }

    /** 维护还原基准并按需追加小地图拉起块；返回是否可用（块存在且回读确认）。 */
    private static boolean installBoot(FtpChannel ftp, Result r, byte[] cur) {
        String text = new String(cur, UTF8);
        boolean hasBlock = text.contains(BOOT_MARK);

        // 还原基准：永远保存"不含小地图块"的版本，供 restore 回写
        long bakSize = -1;
        try {
            bakSize = ftp.size(SREBOOT_BAK);
        } catch (Throwable t) {
            r.add("· SIZE " + SREBOOT_BAK + " 异常：" + t);
        }
        if (bakSize <= 0) {
            try {
                ftp.stor(SREBOOT_BAK, stripMmBlock(text).getBytes(UTF8));
                r.add("· 已写还原基准 " + SREBOOT_BAK + "（不含小地图块）");
            } catch (Throwable t) {
                r.add("· 写还原基准失败（还原时将退回在线剥离）：" + t);
            }
        } else {
            r.add("· 还原基准 " + SREBOOT_BAK + " 已存在（" + bakSize + "B），保留不动");
        }

        if (hasBlock) {
            r.bootInstalled = true;
            r.add("· srboot.sh 已含小地图拉起块，无需重复写入");
            return true;
        }
        String next = text;
        if (!next.endsWith("\n")) next = next + "\n";
        next = next + MM_BOOT_BLOCK;
        try {
            ftp.stor(SREBOOT, next.getBytes(UTF8));
        } catch (Throwable t) {
            r.add("· 写入 srboot.sh 失败：" + t);
            return false;
        }
        byte[] back = null;
        try {
            back = ftp.retr(SREBOOT);
        } catch (Throwable t) {
            r.add("· 回读 srboot.sh 失败：" + t);
        }
        boolean ok = back != null && new String(back, UTF8).contains(BOOT_MARK);
        r.bootInstalled = ok;
        r.add(ok ? "· 已写入小地图拉起块并回读确认" : "· 写入后回读未见小地图拉起块（写入未生效）");
        return ok;
    }

    /* ------------------------------------------------------------------ */
    /* 探测（真实状态）                                                     */
    /* ------------------------------------------------------------------ */

    public static Result probe(Context ctx) {
        return probe(ctx, HOST, PORT);
    }

    public static Result probe(Context ctx, String host, int port) {
        long t0 = System.currentTimeMillis();
        Result r = new Result();
        r.needsReboot = false;
        FtpChannel ftp = new FtpChannel(host, port);
        try {
            ftp.open(5000);
            ftp.setDataTimeout(8000);
            r.stage = "VERIFY";
            String why = validate(ctx, ftp, r);
            r.ok = why == null;
            r.msg = r.ok
                    ? "仪表侧脚本已就位（文件 MD5 与本地一致，srboot.sh 含小地图拉起块）"
                    : ("未部署 / 部署不完整：" + why);
            r.add("· 探测结论：ok=" + r.ok + (r.ok ? "" : "，" + why));
            return r;
        } catch (Throwable t) {
            r.ok = false;
            r.stage = "EXCEPTION";
            r.msg = "探测失败（FTP 不可达）：" + t;
            r.add("· " + r.msg);
            return r;
        } finally {
            try {
                ftp.close();
            } catch (Throwable ignore) {
            }
            r.add("· 耗时 " + (System.currentTimeMillis() - t0) + " ms");
        }
    }

    /** 截断 FTP 原始应答，便于写进日志 */
    static String trimResp(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim().replace("\r", " ").replace("\n", " | ");
        return t.length() > 200 ? t.substring(0, 200) + "..." : t;
    }

    /** LIST 行取文件名（vsftpd 长格式：权限 链接 属主 属组 大小 月 日 时 名） */
    static String listName(String line) {
        if (line == null) {
            return "";
        }
        String[] p = line.trim().split("\\s+");
        return p.length == 0 ? "" : p[p.length - 1];
    }

    private static String dumpOne(FtpChannel ftp, String remoteDir, String label) {
        StringBuilder sb = new StringBuilder();
        try {
            java.util.List<String> ls = ftp.list(remoteDir);
            sb.append("--- LIST ").append(label).append(" → 应答码 ").append(ftp.lastCode())
                    .append("，共 ").append(ls.size()).append(" 行 ---");
            if (ls.isEmpty()) {
                sb.append("\n  （空目录）");
            }
            for (int i = 0; i < ls.size() && i < 30; i++) {
                sb.append("\n  ").append(ls.get(i));
            }
            if (ls.size() > 30) {
                sb.append("\n  ... 其余 ").append(ls.size() - 30).append(" 行省略 ...");
            }
        } catch (Throwable t) {
            sb.append("--- LIST ").append(label).append(" 失败：").append(t)
                    .append(" ｜ 原始应答：").append(trimResp(ftp.lastResponse())).append(" ---");
        }
        return sb.toString();
    }

    /** 仪表真实清单取证：LIST /data、LIST /data/sr、每个文件 SIZE、p7boot.sh 与 srboot.sh 状态 */
    static String dumpDirs(FtpChannel ftp) {
        StringBuilder sb = new StringBuilder("===== 仪表真实清单取证 =====");
        sb.append("\n").append(dumpOne(ftp, ".", "/data"));
        sb.append("\n").append(dumpOne(ftp, DIR, "/data/sr"));
        try {
            java.util.List<String> ls = ftp.list(DIR);
            if (!ls.isEmpty()) {
                sb.append("\n--- /data/sr 逐文件 SIZE ---");
                for (String line : ls) {
                    String nm = listName(line);
                    if (nm.isEmpty() || ".".equals(nm) || "..".equals(nm)) {
                        continue;
                    }
                    long sz;
                    try {
                        sz = ftp.size(DIR + "/" + nm);
                    } catch (Throwable t) {
                        sz = -1L;
                    }
                    sb.append("\n  ").append(nm).append("  SIZE=").append(sz);
                }
            }
        } catch (Throwable t) {
            sb.append("\n--- /data/sr 逐文件 SIZE 失败：").append(t).append(" ---");
        }
        for (String[] pair : new String[][]{{SREBOOT, SREBOOT_ABS}, {P7BOOT, "/data/p7assist/p7boot.sh"}}) {
            long sz;
            try {
                sz = ftp.size(pair[0]);
            } catch (Throwable t) {
                sz = -1L;
            }
            sb.append("\n关键脚本 ").append(pair[1]).append(" → SIZE=").append(sz)
                    .append(sz > 0 ? "（存在）" : "（不存在或不可读）");
        }
        return sb.toString();
    }

    /**
     * 真校验：FILES 逐个 SIZE + MD5(与 assets/mm 比对) + srboot.sh 存在且含 BOOT_MARK。
     * 返回 null 表示全部达标；否则返回首个不达标原因的简短描述。
     */
    private static String validate(Context ctx, FtpChannel ftp, Result r) {
        r.filesOk = 0;
        r.filesTotal = FILES.length;
        r.missing.clear();
        boolean md5All = true;
        for (String name : FILES) {
            String remote = DIR + "/" + name;
            long sz = -1;
            try {
                sz = ftp.size(remote);
            } catch (Throwable t) {
                r.add("· SIZE " + remote + " 异常：" + t);
            }
            byte[] local = null;
            try {
                local = ctx == null ? null : readAsset(ctx, "mm/" + name);
            } catch (Throwable t) {
                r.add("· 读本地 assets/mm/" + name + " 失败：" + t);
            }
            String lm = local == null ? "" : FtpChannel.md5Hex(local);
            String rm = "";
            if (sz > 0) {
                try {
                    byte[] back = ftp.retr(remote);
                    rm = back == null ? "" : FtpChannel.md5Hex(back);
                } catch (Throwable t) {
                    r.add("· RETR " + remote + " 异常：" + t);
                }
            }
            boolean sizeOk = sz > 0;
            boolean md5Ok = sizeOk && lm.length() > 0 && lm.equalsIgnoreCase(rm);
            if (!sizeOk) {
                r.missing.add(name);
            } else if (!md5Ok) {
                r.missing.add(name + "(MD5不一致)");
            }
            if (sizeOk && lm.length() > 0 && !md5Ok) md5All = false;
            if (sizeOk) r.filesOk++;
            r.add("· " + ABS_DIR + "/" + name + " " + (sizeOk ? sz + "B" : "缺失")
                    + " md5=" + (rm.length() == 0 ? "-" : rm)
                    + (lm.length() == 0 ? "（无本地基准）" : (md5Ok ? " 一致" : " 不一致(本地=" + lm + ")")));
        }
        r.md5Ok = ctx != null && md5All && r.filesOk == FILES.length;

        byte[] boot = null;
        try {
            boot = ftp.retr(SREBOOT);
        } catch (Throwable t) {
            r.add("· RETR " + SREBOOT + " 异常：" + t);
        }
        r.srbootPresent = boot != null && boot.length > 0;
        r.bootBlockOk = r.srbootPresent && new String(boot, UTF8).contains(BOOT_MARK);
        r.add("· " + SREBOOT_ABS + " " + (r.srbootPresent
                ? (r.bootBlockOk ? "存在，含小地图拉起块" : "存在，但缺小地图拉起块")
                : "缺失（SR 链路未部署）"));

        if (r.filesOk < FILES.length) {
            return "脚本文件不完整（" + join(r.missing) + "）";
        }
        if (ctx != null && !r.md5Ok) {
            return "脚本 MD5 与本地安装包不一致（仪表侧可能是旧版本，请重新部署）";
        }
        if (!r.srbootPresent) {
            return SREBOOT_ABS + " 缺失，小地图无开机自启，请先部署 SR";
        }
        if (!r.bootBlockOk) {
            return SREBOOT_ABS + " 内没有小地图拉起块";
        }
        return null;
    }

    /* ------------------------------------------------------------------ */
    /* 还原                                                                */
    /* ------------------------------------------------------------------ */

    public static Result restore(Context ctx) {
        return restore(ctx, HOST, PORT);
    }

    /**
     * 真还原：停进程 → 删脚本与运行态 → 用 .mmbak 回写 srboot.sh → 逐项回读校验。
     * 任一步失败 ok=false，stage 指明失败环节。
     */
    public static Result restore(Context ctx, String host, int port) {
        long t0 = System.currentTimeMillis();
        Result r = new Result();
        r.needsReboot = false;
        FtpChannel ftp = new FtpChannel(host, port);
        try {
            ftp.open(6000);
            ftp.setDataTimeout(20000);
            r.add("· 连接 FTP " + host + ":" + port);

            // 1) 停仪表侧进程（只能走 30510）
            r.stage = "STOP_PROC";
            boolean procStopped = stopProcesses(r);

            // 2) 删脚本与运行态文件（FTP DELE，逐个回读确认）
            r.stage = "DELETE";
            boolean filesGone = removeFiles(ftp, r);

            // 3) 回写 srboot.sh（用还原基准，回读确认不含小地图块）
            r.stage = "RESTORE_BOOT";
            boolean bootGone = restoreBoot(ftp, r);

            r.stage = "VERIFY";
            r.ok = procStopped && filesGone && bootGone;
            if (r.ok) {
                r.msg = "小地图已还原：仪表侧 mmstream/mmframe 进程已停止，脚本与运行态文件已删除，"
                        + "srboot.sh 中的小地图拉起块已移除（SR 链路不受影响）";
                r.add("· 结果：ok=true");
            } else {
                StringBuilder sb = new StringBuilder("还原未完成：");
                if (!procStopped) sb.append("【停进程】仪表侧 mmstream/mmframe 未能停止（30510 通道不可用或进程残留，需重启仪表）；");
                if (!filesGone) sb.append("【删文件】脚本/运行态文件未删净（" + join(r.missing) + "）；");
                if (!bootGone) sb.append("【自启块】srboot.sh 中的小地图拉起块未移除；");
                r.msg = sb.toString();
                r.add("· 结果：ok=false（stage=" + r.stage + "）：" + r.msg);
            }
            return r;
        } catch (Throwable t) {
            r.ok = false;
            r.stage = "EXCEPTION";
            r.msg = "还原失败：" + t;
            r.add("· " + r.msg);
            return r;
        } finally {
            try {
                ftp.close();
            } catch (Throwable ignore) {
            }
            r.add("· 耗时 " + (System.currentTimeMillis() - t0) + " ms");
        }
    }

    /** 杀 mmstream/mmframe 并回读残留数；30510 不可用即视为本环节失败。 */
    private static boolean stopProcesses(Result r) {
        String cmd = "for d in /proc/[0-9]*; do c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); "
                + "case \"$c\" in *mmstream.sh*|*mmframe.sh*) p=${d#/proc/}; kill -9 $p 2>/dev/null;; esac; done; "
                + "sleep 1; rm -rf " + STATE_DIR + "; N=0; "
                + "for d in /proc/[0-9]*; do c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); "
                + "case \"$c\" in *mmstream.sh*|*mmframe.sh*) N=$((N+1));; esac; done; "
                + "echo MMPROC_$N";
        SrRpcClient.RpcResult rr;
        try {
            rr = SrRpcClient.exec(HOST, cmd, RPC_TIMEOUT_MS);
        } catch (Throwable t) {
            rr = null;
            r.add("· 停进程异常：" + t);
        }
        if (rr == null || !rr.ok) {
            r.procAlive = true;
            r.add("· 停进程失败：30510 通道不可用（" + (rr == null ? "null" : rr.brief()) + "）");
            return false;
        }
        int n = SrChejiDeployer.countOf(rr.output, "MMPROC_");
        r.procAlive = n != 0;
        r.add("· 停进程：残留 mmstream/mmframe 进程数=" + (n < 0 ? "未知" : String.valueOf(n))
                + "（同时清理 " + STATE_DIR + "）");
        return n == 0;
    }

    /** 删除小地图文件与运行态文件，逐个回读（SIZE<0）确认。 */
    private static boolean removeFiles(FtpChannel ftp, Result r) {
        boolean all = true;
        r.missing.clear();
        List<String> targets = new ArrayList<String>();
        for (String name : FILES) targets.add(DIR + "/" + name);
        for (String rel : RUNTIME) targets.add(rel);
        for (String rel : targets) {
            long before = -1;
            try {
                before = ftp.size(rel);
            } catch (Throwable t) {
                r.add("· SIZE " + rel + " 异常：" + t);
            }
            if (before < 0) {
                r.add("· /data/" + rel + " 本就不存在");
                continue;
            }
            boolean del = false;
            try {
                del = ftp.del(rel);
            } catch (Throwable t) {
                r.add("· DELE " + rel + " 异常：" + t);
            }
            long after = -1;
            try {
                after = ftp.size(rel);
            } catch (Throwable t) {
                r.add("· SIZE " + rel + " 复检异常：" + t);
            }
            boolean gone = after < 0;
            r.add("· 删除 /data/" + rel + " -> " + (gone ? "已删除（回读确认）" : ("仍存在（DELE 返回 " + del + "）")));
            if (!gone) {
                all = false;
                r.missing.add(rel);
            }
        }
        r.fileGone = all;
        return all;
    }

    /** 用 .mmbak 回写 srboot.sh；无备份时在线剥离小地图块。回读确认无 BOOT_MARK。 */
    private static boolean restoreBoot(FtpChannel ftp, Result r) {
        byte[] bak = null;
        try {
            bak = ftp.retr(SREBOOT_BAK);
        } catch (Throwable t) {
            r.add("· 读还原基准失败：" + t);
        }
        byte[] cur = null;
        try {
            cur = ftp.retr(SREBOOT);
        } catch (Throwable t) {
            r.add("· 读 srboot.sh 失败：" + t);
        }
        if (cur == null || cur.length == 0) {
            r.bootBlockGone = true;
            r.add("· " + SREBOOT_ABS + " 不存在，无需处理自启块");
            try {
                ftp.del(SREBOOT_BAK);
            } catch (Throwable ignore) {
            }
            return true;
        }
        String text = new String(cur, UTF8);
        if (!text.contains(BOOT_MARK)) {
            r.bootBlockGone = true;
            r.add("· " + SREBOOT_ABS + " 已无小地图拉起块");
            try {
                ftp.del(SREBOOT_BAK);
            } catch (Throwable ignore) {
            }
            return true;
        }
        boolean fromBak = bak != null && bak.length > 0 && !new String(bak, UTF8).contains(BOOT_MARK);
        byte[] target = fromBak ? bak : stripMmBlock(text).getBytes(UTF8);
        if (target.length == 0) {
            target = ("#!/system/bin/sh\n").getBytes(UTF8);
        }
        try {
            ftp.stor(SREBOOT, target);
        } catch (Throwable t) {
            r.add("· 回写 " + SREBOOT_ABS + " 失败：" + t);
            return false;
        }
        byte[] back = null;
        try {
            back = ftp.retr(SREBOOT);
        } catch (Throwable t) {
            r.add("· 回读 " + SREBOOT_ABS + " 失败：" + t);
        }
        boolean gone = back != null && !new String(back, UTF8).contains(BOOT_MARK);
        r.bootBlockGone = gone;
        r.add(gone
                ? ("· 已还原 " + SREBOOT_ABS + "（来源：" + (fromBak ? SREBOOT_BAK : "在线剥离小地图块") + "，回读确认无小地图块）")
                : ("· 还原后回读 " + SREBOOT_ABS + " 仍含小地图块"));
        if (gone) {
            try {
                ftp.del(SREBOOT_BAK);
            } catch (Throwable ignore) {
            }
        }
        return gone;
    }

    /**
     * 剥离 srboot.sh 中小地图拉起块：从含 BOOT_MARK 的注释行开始，到其后第一个以
     * "}" 或 "fi" 结尾的行（块结束）为止。
     */
    static String stripMmBlock(String text) {
        if (text == null) return "";
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder(text.length());
        boolean skip = false;
        for (String line : lines) {
            if (!skip && line.contains(BOOT_MARK)) {
                skip = true;
                continue;
            }
            if (skip) {
                String t = line.trim();
                if (t.equals("}") || t.equals("fi")) skip = false;
                continue;
            }
            sb.append(line).append('\n');
        }
        String out = sb.toString();
        while (out.endsWith("\n\n")) out = out.substring(0, out.length() - 1);
        return out;
    }

    /** 抽出 srboot.sh 中的小地图拉起块（含结束行）；无块返回 null。 */
    static String extractMmBlock(String text) {
        if (text == null || !text.contains(BOOT_MARK)) return null;
        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder(600);
        boolean inside = false;
        for (String line : lines) {
            if (!inside && line.contains(BOOT_MARK)) {
                inside = true;
                sb.append(line).append('\n');
                continue;
            }
            if (inside) {
                sb.append(line).append('\n');
                String t = line.trim();
                if (t.equals("}") || t.equals("fi")) break;
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /**
     * 生成"仅保留小地图拉起"的最小 srboot.sh（SR 还原、但小地图仍部署时使用，避免连带坏掉地图自启）。
     */
    public static String mmOnlyBoot(String text) {
        String block = extractMmBlock(text);
        if (block == null) return null;
        return "#!/system/bin/sh\n"
                + "# 由 P7 SHOW 生成：SR 链路已还原，仅保留小地图拉起（" + BOOT_MARK + "）\n"
                + "DIR=" + ABS_DIR + "\n"
                + "log(){ echo \"$(date +%F' '%T) $*\" >> \"$DIR/log/boot.log\" 2>/dev/null; }\n"
                + block;
    }

    /* ------------------------------------------------------------------ */
    /* 工具                                                                */
    /* ------------------------------------------------------------------ */

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append('、');
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    static byte[] readAsset(Context ctx, String path) {
        if (ctx == null) return null;
        InputStream in = null;
        try {
            in = ctx.getAssets().open(path);
            ByteArrayOutputStream bo = new ByteArrayOutputStream(8192);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        } catch (IOException e) {
            Log.w(TAG, "readAsset " + path + ": " + e);
            return null;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }
}
