package com.show.p7;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 车友方案仪表部署器（v2.2.6-beta26）。
 *
 * 与既有链路完全隔离：
 *   - 不改动 SrDeployer（P7Show 自有 sr_probe 脚本部署）
 *   - 不改动 SrBinDeployer / FtpSrDeployer（srbridge 二进制投送）
 *   - 灰度开关 sr_cheji_enable 默认关闭，未开启时 deploy()/restore() 直接拒绝
 *
 * 投送内容：assets/sr_fwd/ 下 10 个脚本 + srfwd（已编译 32-bit ARM ELF，字节原样打包）
 * 落位目录：/data/sr/（FTP chroot 在 /data，故 FTP 侧路径为 sr/xxx）
 *
 * 通道约束（实测）：
 *   - 仪表 FTP 仅支持 MKD/SIZE/MDTM/STOR/RETR/LIST；DELE 回 550、SITE CHMOD 回 500
 *   - 因此 chmod 0755 与删除动作必须经 30510 管理通道执行 shell
 *   - 30510 不可用时：文件照传、自启走 p7boot.sh 兜底，需重启仪表生效
 *
 * 自启双保险：
 *   1) /etc/rc.d/rc.local 追加一行（30510 执行，需临时 remount rw）
 *   2) /data/p7assist/p7boot.sh 追加同一行（FTP 追加，失败回滚原文）
 */
public class SrChejiDeployer {

    private static final String TAG = "SrChejiDeployer";
    private static final Charset UTF8 = Charset.forName("UTF-8");

    /* ---------------- 灰度开关 ---------------- */

    private static final String PREFS = "sr_cheji_prefs";
    private static final String KEY_GATE = "sr_cheji_enable";
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    /* ================= v2.2.16：任务锁（租约 + 看门狗 + 强制接管） ================= */
    /** 租约超时：任何任务运行超过该时长视为僵死，自动释放，杜绝锁永久卡死 */
    public static final long LOCK_LEASE_MS = 300000L;

    private static volatile String sLockName = "";
    private static volatile long sLockStartAt = 0L;
    private static volatile int sLockTaken = 0;

    /** 看门狗最近一次自动释放的说明（含任务名与已运行时长），供前端展示 */
    static volatile String sLockNote = "";

    public static final class TaskLock {

        public static synchronized boolean acquire(String name, boolean force, StringBuilder why) {
            long now = System.currentTimeMillis();
            if (RUNNING.get()) {
                long run = sLockStartAt > 0 ? now - sLockStartAt : -1L;
                boolean expired = sLockStartAt > 0 && run > LOCK_LEASE_MS;
                if (!force && !expired) {
                    if (why != null) {
                        why.append("已有任务在进行中：").append(sLockName)
                                .append("（已运行 ").append(run < 0 ? 0 : run / 1000).append(" 秒）");
                    }
                    return false;
                }
                sLockTaken++;
                Log.w(TAG, "lock takeover(" + (expired ? "expired" : "force") + "): "
                        + sLockName + " run=" + run + "ms -> " + name);
            }
            RUNNING.set(true);
            sLockName = name;
            sLockStartAt = now;
            if (why != null) {
                why.setLength(0);
            }
            return true;
        }

        public static synchronized void release() {
            RUNNING.set(false);
            sLockName = "";
            sLockStartAt = 0L;
        }

        /** 强制中断并解锁，返回被中断任务的描述（空串表示本来就没有任务） */
        public static synchronized String forceRelease(String who) {
            if (!RUNNING.get()) {
                return "";
            }
            long run = sLockStartAt > 0 ? (System.currentTimeMillis() - sLockStartAt) / 1000 : 0L;
            String old = sLockName + "（已运行 " + run + " 秒）";
            RUNNING.set(false);
            sLockName = "";
            sLockStartAt = 0L;
            sLockNote = "已强制中断任务：「" + old + "」（操作者：" + who + "）";
            Log.w(TAG, "lock force released by " + who + ": " + old);
            return old;
        }

        /** 看门狗：租约到期自动释放 */
        public static synchronized void reap() {
            if (!RUNNING.get() || sLockStartAt <= 0) {
                return;
            }
            long run = System.currentTimeMillis() - sLockStartAt;
            if (run > LOCK_LEASE_MS) {
                long sec = run / 1000;
                sLockNote = "看门狗已自动释放超时任务：「" + sLockName + "」（已运行 " + sec
                        + " 秒，租约 " + (LOCK_LEASE_MS / 1000) + " 秒）";
                Log.w(TAG, "lock lease expired, auto release: " + sLockName + " run=" + run + "ms");
                RUNNING.set(false);
                sLockName = "";
                sLockStartAt = 0L;
            }
        }

        public static synchronized String info() {
            if (!RUNNING.get()) {
                return "\"locked\":false,\"lock_name\":\"\",\"lock_run_ms\":0,\"lock_lease_ms\":" + LOCK_LEASE_MS
                    + ",\"lock_note\":\"" + jsonEsc(sLockNote) + "\"";
            }
            long run = sLockStartAt > 0 ? System.currentTimeMillis() - sLockStartAt : 0L;
            return "\"locked\":true,\"lock_name\":\"" + jsonEsc(sLockName) + "\",\"lock_run_ms\":" + run
                    + ",\"lock_expired\":" + (run > LOCK_LEASE_MS)
                    + ",\"lock_lease_ms\":" + LOCK_LEASE_MS
                    + ",\"lock_takeovers\":" + sLockTaken
                    + ",\"lock_note\":\"" + jsonEsc(sLockNote) + "\"";
        }
    }

    /* ---------------- 仪表侧常量 ---------------- */

    /** 仪表落位目录（绝对路径） */
    public static final String LOCAL_DIR = "/data/sr";
    /** FTP 侧目录名（FTP chroot 在 /data） */
    public static final String FTP_DIR = "sr";
    /** 仪表助手自启脚本（FTP 侧相对路径） */
    /** 诊断用的 srboot.sh 相对路径（FTP chroot 在 /data） */
    public static final String SRBOOT_REL = "sr/srboot.sh";
    public static final String P7BOOT = "p7assist/p7boot.sh";
    public static final String P7BOOT_BAK = "p7assist/p7boot.sh.srchejibak";
    /** 系统级自启文件（只能经 30510 读写） */
    public static final String RC_LOCAL = "/etc/rc.d/rc.local";
    /** APK 内资源目录 */
    public static final String ASSET_DIR = "sr_fwd";

    /** 自启行：自带注释，grep 路径即可整行删除 */
    public static final String BOOT_LINE =
            "[ -f /data/sr/srboot.sh ] && sh /data/sr/srboot.sh &  # 车机SR 开机自启（勿删）";
    /** 自启标记（行内出现该路径即视为已装） */
    public static final String MARK = "/data/sr/srboot.sh";

    /** 投送清单（顺序敏感：srframe 依赖 srparse；srfwd 为二进制） */
    public static final String[] FILES = {
            "srparse.awk", "srframe.sh", "srstream.sh", "srboot.sh",
            "srwatch.sh", "srbootinstall.sh", "srbootuninstall.sh",
            // 事件驱动取数：srmon.on 存在时 srboot 用这两个（纯脚本 8~10fps）
            "srmon.awk", "srmon.sh",
            // 常驻取数：Go 交叉编译 32-bit ARM 二进制 + 启动包装
            "srfwd", "srfwd.sh"
    };

    /** srfwd 二进制期望大小与 SHA256（打包自检用，防止 Gradle 压缩/换行改写） */
    public static final long SRFWD_SIZE = 3211424L;
    public static final String SRFWD_SHA256 = "cecd8f352511bbe9c2d9f7777dd1cc7e894b1c68616997c265980efd9843e1be";

    /** 车机侧接收端口（写入 /data/sr/port，srboot/srfwd 据此回连） */
    public static final int RECV_PORT = 7000;

    public static final int FTP_OPEN_TIMEOUT_MS = 8000;
    public static final int FTP_DATA_TIMEOUT_MS = 20000;
    public static final int RPC_TIMEOUT_MS = 25000;
    public static final String CHANNEL_FTP = "FTP";
    public static final String CHANNEL_30510 = "30510";

    private static final String[] SCRIPTS_FOR_KILL = {
            LOCAL_DIR + "/srstream.sh",
            LOCAL_DIR + "/srmon.sh",
            LOCAL_DIR + "/srfwd.sh",
            LOCAL_DIR + "/srwatch.sh"
    };

    /* ---------------- 对外接口 ---------------- */

    public interface Callback {
        void onStep(int no, String name, String detail, boolean ok);
    }

    public static final class Result {
        public boolean ok = false;
        public String stage = "INIT";
        public String message = "";
        public boolean needReboot = false;
        public String host = "";
        public String channel = "";
        public int filesOk = 0;
        public int filesTotal = FILES.length;
        public long srfwdSize = -1L;
        public String srfwdSha256 = "";
        public boolean rcOk = false;
        public int rcCount = -1;
        public boolean p7bootMark = false;
        public int procCount = -1;
        public boolean filesGone = false;
        /** 还原：srboot.sh 是否已按预期处理（删除 / 改写为仅地图） */
        public boolean srbootGone = false;
        /** 还原：小地图脚本是否已清空 */
        public boolean mmGone = false;
        /** 还原：/data/sr 剩余条目数（-1=未知） */
        public int dirCount = -1;
        /** 还原：小地图残留进程数（-1=未知） */
        public int mmProcCount = -1;
        /** 还原场景：all / sr / mm */
        public String scenario = "all";
        public long totalMs = 0L;
        public final List<String> logs = new ArrayList<>(32);

        void add(String line) {
            if (line == null) return;
            if (logs.size() < 200) logs.add(line);
            Log.i(TAG, line);
        }

        public String toJson() {
            StringBuilder sb = new StringBuilder(768);
            sb.append('{');
            sb.append("\"ok\":").append(ok);
            sb.append(",\"stage\":\"").append(jsonEsc(stage)).append('"');
            sb.append(",\"message\":\"").append(jsonEsc(message)).append('"');
            sb.append(",\"need_reboot\":").append(needReboot);
            sb.append(",\"host\":\"").append(jsonEsc(host)).append('"');
            sb.append(",\"channel\":\"").append(jsonEsc(channel)).append('"');
            sb.append(",\"files_ok\":").append(filesOk);
            sb.append(",\"files_total\":").append(filesTotal);
            sb.append(",\"srfwd_size\":").append(srfwdSize);
            sb.append(",\"srfwd_sha256\":\"").append(jsonEsc(srfwdSha256)).append('"');
            sb.append(",\"rc_ok\":").append(rcOk);
            sb.append(",\"rc_count\":").append(rcCount);
            sb.append(",\"p7boot_mark\":").append(p7bootMark);
            sb.append(",\"proc_count\":").append(procCount);
            sb.append(",\"files_gone\":").append(filesGone);
            sb.append(",\"srboot_gone\":").append(srbootGone);
            sb.append(",\"mm_gone\":").append(mmGone);
            sb.append(",\"dir_count\":").append(dirCount);
            sb.append(",\"mm_proc_count\":").append(mmProcCount);
            sb.append(",\"scenario\":\"").append(jsonEsc(scenario)).append('"');
            sb.append(",\"total_ms\":").append(totalMs);
            sb.append(",\"logs\":[");
            for (int i = 0; i < logs.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(jsonEsc(logs.get(i))).append('"');
            }
            sb.append("]}");
            return sb.toString();
        }
    }

    /* ---------------- 灰度开关 ---------------- */

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean gateOn(Context ctx) {
        try {
            return prefs(ctx).getBoolean(KEY_GATE, false);
        } catch (Throwable t) {
            Log.w(TAG, "gateOn failed: " + t);
            return false;
        }
    }

    public static void setGate(Context ctx, boolean on) {
        try {
            prefs(ctx).edit().putBoolean(KEY_GATE, on).apply();
        } catch (Throwable t) {
            Log.w(TAG, "setGate failed: " + t);
        }
    }

    public static boolean isRunning() {
        TaskLock.reap();
        return RUNNING.get();
    }

    /* ---------------- 资源读取 ---------------- */

    static byte[] readAsset(Context ctx, String name) throws IOException {
        InputStream in = null;
        try {
            in = ctx.getAssets().open(ASSET_DIR + "/" + name);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignore) {
                }
            }
        }
    }

    /**
     * 脚本统一 LF：仪表 busybox 的 sh/awk 遇到 CRLF 会报 "not found" 或语法错误。
     * srfwd 是 ELF 二进制，严禁做任何字符处理，必须字节原样投送。
     */
    private static byte[] scriptBytes(byte[] raw) {
        boolean hasCr = false;
        for (byte b : raw) {
            if (b == '\r') {
                hasCr = true;
                break;
            }
        }
        if (!hasCr) return raw;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length);
        for (byte b : raw) {
            if (b != '\r') bos.write(b);
        }
        return bos.toByteArray();
    }

    public static String assetInfoJson(Context ctx) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"dir\":\"").append(ASSET_DIR).append('"');
        sb.append(",\"files\":").append(FILES.length);
        long size = -1L;
        String sha = "";
        String err = "";
        try {
            byte[] bin = readAsset(ctx, "srfwd");
            size = bin.length;
            sha = FtpChannel.md5Hex(bin);
        } catch (Throwable t) {
            err = String.valueOf(t.getMessage());
        }
        sb.append(",\"srfwd_size\":").append(size);
        sb.append(",\"srfwd_md5\":\"").append(jsonEsc(sha)).append('"');
        sb.append(",\"srfwd_expect_size\":").append(SRFWD_SIZE);
        sb.append(",\"srfwd_expect_sha256\":\"").append(SRFWD_SHA256).append('"');
        sb.append(",\"size_ok\":").append(size == SRFWD_SIZE);
        if (!err.isEmpty()) sb.append(",\"error\":\"").append(jsonEsc(err)).append('"');
        sb.append('}');
        return sb.toString();
    }

    /* ---------------- 部署 ---------------- */

    public static Result deploy(Context ctx, String host, int port, Callback cb) {
        return deploy(ctx, host, port, cb, false);
    }

    public static Result deploy(Context ctx, String host, int port, Callback cb, boolean force) {
        Result r = new Result();
        long t0 = System.currentTimeMillis();
        r.host = host;
        if (!gateOn(ctx)) {
            r.stage = "GATE";
            r.message = "车友方案灰度开关未开启（sr_cheji_enable=false）";
            r.totalMs = System.currentTimeMillis() - t0;
            return r;
        }
        StringBuilder lockWhy = new StringBuilder();
        if (!TaskLock.acquire("SR/小地图部署", force, lockWhy)) {
            r.stage = "BUSY";
            r.message = lockWhy.toString();
            r.totalMs = System.currentTimeMillis() - t0;
            return r;
        }
        FtpChannel ftp = new FtpChannel(host, port);
        byte[] bootBak = null;
        try {
            /* 1) 资产自检：srfwd 大小 + 全部文件可读 */
            step(cb, 1, "资产自检", "读取 assets/" + ASSET_DIR, true);
            byte[][] payload = new byte[FILES.length][];
            for (int i = 0; i < FILES.length; i++) {
                byte[] raw = readAsset(ctx, FILES[i]);
                if ("srfwd".equals(FILES[i])) {
                    payload[i] = raw;
                    r.srfwdSize = raw.length;
                    r.srfwdSha256 = sha256OrEmpty(raw);
                } else {
                    payload[i] = scriptBytes(raw);
                }
                if (payload[i].length == 0) {
                    r.stage = "ASSET";
                    r.message = "包内资源为空：" + FILES[i];
                    return finish(r, t0, cb);
                }
            }
            r.add("资产自检通过：" + FILES.length + " 个文件，srfwd " + r.srfwdSize + " 字节");
            if (r.srfwdSize != SRFWD_SIZE) {
                r.stage = "ASSET";
                r.message = "srfwd 大小异常（期望 " + SRFWD_SIZE + "，实际 " + r.srfwdSize + "）";
                return finish(r, t0, cb);
            }

            /* 2) 打开 FTP 通道 */
            step(cb, 2, "连接仪表 FTP", host + ":" + port, true);
            try {
                ftp.open(FTP_OPEN_TIMEOUT_MS);
            } catch (IOException e) {
                r.stage = "FTP_OPEN";
                r.message = "FTP 连接失败：" + safe(e);
                return finish(r, t0, cb);
            }
            ftp.setDataTimeout(FTP_DATA_TIMEOUT_MS);
            r.channel = CHANNEL_FTP;
            ftp.mkd(FTP_DIR);
            r.add("FTP 就绪，目录 " + FTP_DIR + " 已确认");

            /* 3) 备份 p7boot.sh（只在真存在时备份，避免用空内容覆盖好备份） */
            step(cb, 3, "备份 p7boot.sh", P7BOOT, true);
            try {
                byte[] b = ftp.retr(P7BOOT);
                if (b != null && b.length > 0) {
                    bootBak = b;
                    r.add("p7boot.sh 已备份，" + b.length + " 字节");
                } else {
                    r.add("仪表上没有 " + P7BOOT + "（仪表助手未安装），自启只能靠 rc.local");
                }
            } catch (IOException e) {
                r.add("读取 p7boot.sh 失败：" + safe(e));
            }

            /* 4) 停旧进程：仪表 ps 不输出完整 cmdline，必须扫 /proc 精确匹配 */
            step(cb, 4, "停止旧进程", "扫描 /proc", true);
            SrRpcClient.RpcResult k = rpc(host, killAllCmd() + "sleep 1");
            r.add("停旧进程：" + brief(k));

            /* 5) 逐文件 STOR → RETR → MD5 比对 */
            step(cb, 5, "投送脚本", FILES.length + " 个文件", true);
            int bad = 0;
            for (int i = 0; i < FILES.length; i++) {
                String name = FILES[i];
                String remote = FTP_DIR + "/" + name;
                byte[] data = payload[i];
                try {
                    long written = ftp.stor(remote, data);
                    byte[] back = ftp.retr(remote);
                    boolean same = back != null && back.length > 0
                            && FtpChannel.md5Hex(back).equals(FtpChannel.md5Hex(data));
                    if (same) {
                        r.filesOk++;
                        r.add("✓ " + name + " " + data.length + "B / 回读 " + back.length + "B 一致");
                    } else {
                        bad++;
                        r.add("✗ " + name + " 回读不一致（写 " + data.length + "B，回读 "
                                + (back == null ? "null" : back.length + "B") + "）");
                    }
                } catch (IOException e) {
                    bad++;
                    r.add("✗ " + name + " 投送失败：" + safe(e));
                }
                step(cb, 5, "投送脚本", (i + 1) + "/" + FILES.length + " " + name, bad == 0);
            }
            if (bad > 0) {
                r.stage = "UPLOAD";
                r.message = "有 " + bad + " 个文件回读校验不一致，部署中止";
                rollbackBoot(ftp, bootBak, r);
                return finish(r, t0, cb);
            }

            /* 6) 写入回连端口（7000 被占用时车机侧可随时改） */
            try {
                byte[] pb = String.valueOf(RECV_PORT).getBytes(UTF8);
                ftp.stor(FTP_DIR + "/port", pb);
                byte[] pback = ftp.retr(FTP_DIR + "/port");
                r.add("port 已写入并回读：" + (pback == null ? "null" : new String(pback, UTF8).trim()));
            } catch (IOException e) {
                r.add("写 port 失败（不影响启动，srboot 默认 7000）：" + safe(e));
            }

            /* 7) 30510：chmod 0755 + 装自启 + 立即拉起（免重启） */
            step(cb, 6, "30510 装自启", "chmod + 自启行", true);
            boolean mgmt = SrRpcClient.probeTcp(host, SrRpcClient.RPC_PORT, 800);
            String out = "";
            if (mgmt) {
                r.add("30510 通道可用，执行 srbootinstall.sh");
                out = rpcOut(host, "chmod 755 " + LOCAL_DIR + "/srfwd 2>/dev/null; "
                        + "sh " + LOCAL_DIR + "/srbootinstall.sh; echo SRINST_DONE");
                boolean instOk = out.contains("SRINST_DONE");
                r.add(instOk ? "✓ srbootinstall.sh 执行完成（chmod + p7boot 自启）"
                        : "✗ srbootinstall.sh 未返回 SRINST_DONE");
                String rcOut = rpcOut(host, rcInstallCmd());
                r.rcCount = countOf(rcOut, "RCCNT_");
                r.rcOk = r.rcCount > 0;
                r.add(r.rcOk ? "✓ rc.local 自启行已就位（命中 " + r.rcCount + " 处）"
                        : "✗ rc.local 未写入（文件不存在或无权限），结果：" + oneLine(rcOut));
                r.channel = CHANNEL_30510;
            } else {
                r.add("30510 不可用：chmod 与 rc.local 写入无法执行，自启改由 p7boot.sh 兜底，需重启仪表生效");
                r.needReboot = true;
            }

            /* 8) 立即拉起（免重启）：srboot.sh 自行 chmod、清 D-Bus 缓存、按 srfwd>srmon>stream 选档 */
            if (mgmt) {
                step(cb, 7, "立即拉起", "srboot.sh", true);
                String runOut = rpcOut(host, "setsid sh " + LOCAL_DIR + "/srboot.sh >"
                        + LOCAL_DIR + "/log/boot.out 2>&1 < /dev/null & sleep 4; " + procAuditCmd());
                r.procCount = countOf(runOut, "SRPROC_");
                if (r.procCount > 0) {
                    r.add("✓ 已拉起，运行中进程数 " + r.procCount);
                } else if (r.procCount == 0) {
                    r.add("拉起后进程数为 0（可能在等 D-Bus，约 60s 内会自行重试）");
                } else {
                    r.add("拉起结果无法确认：" + oneLine(runOut));
                }
            }

            /* 9) p7boot.sh 兜底追加（rc.local 万一没写成功还有它） */
            step(cb, 8, "p7boot.sh 兜底", bootBak == null ? "无原文件" : "追加自启行", true);
            try {
                byte[] cur = bootBak;
                if (cur == null) {
                    try {
                        cur = ftp.retr(P7BOOT);
                    } catch (IOException ignore) {
                    }
                }
                if (cur == null || cur.length == 0) {
                    r.add("未取到 p7boot.sh，跳过兜底追加");
                } else {
                    String txt = new String(cur, UTF8);
                    if (txt.contains(MARK)) {
                        r.p7bootMark = true;
                        r.add("p7boot.sh 已有 SR 自启入口，跳过");
                    } else {
                        String merged = stripAutostart(txt);
                        if (!merged.endsWith("\n")) merged = merged + "\n";
                        merged = merged + BOOT_LINE + "\n";
                        ftp.stor(P7BOOT, merged.getBytes(UTF8));
                        byte[] nb = ftp.retr(P7BOOT);
                        if (nb != null && new String(nb, UTF8).contains(MARK)) {
                            r.p7bootMark = true;
                            r.add("✓ 已追加 SR 自启入口到 p7boot.sh（兜底）");
                        } else {
                            r.add("✗ p7boot.sh 写入后未检出标记，回滚原文");
                            rollbackBoot(ftp, bootBak, r);
                        }
                    }
                }
            } catch (IOException e) {
                r.add("写 p7boot.sh 失败，回滚原文：" + safe(e));
                rollbackBoot(ftp, bootBak, r);
            }

            /* 10) 终检：文件在位 + 自启标记 */
            step(cb, 9, "终检", "文件与自启", true);
            int present = 0;
            StringBuilder miss = new StringBuilder();
            for (String name : FILES) {
                try {
                    long sz = ftp.size(FTP_DIR + "/" + name);
                    if (sz > 0) present++;
                    else miss.append(name).append(' ');
                } catch (IOException e) {
                    miss.append(name).append(' ');
                }
            }
            r.filesOk = present;
            if (present == FILES.length) {
                r.ok = true;
                r.stage = "DONE";
                String auto;
                if (r.rcOk && r.p7bootMark) auto = "rc.local+p7boot";
                else if (r.rcOk) auto = "rc.local";
                else if (r.p7bootMark) auto = "p7boot";
                else auto = "无（需重启后依赖 p7boot.sh）";
                if (mgmt && r.procCount > 0) {
                    r.message = "部署完成并已立即拉起（自启：" + auto + "，进程 " + r.procCount + "）";
                } else if (mgmt) {
                    r.message = "部署完成，已执行拉起但未见进程（可能仍在等 D-Bus），重启仪表可兜底";
                    r.needReboot = false;
                } else {
                    r.message = "部署完成，文件已全部落位；30510 不可用，需重启仪表生效（自启：" + auto + "）";
                    r.needReboot = true;
                }
            } else {
                r.stage = "VERIFY";
                r.message = "终检失败：仅 " + present + "/" + FILES.length + " 个文件在位"
                        + (miss.length() > 0 ? "，缺失 " + miss.toString().trim() : "");
            }
            return finish(r, t0, cb);
        } catch (Throwable t) {
            Log.w(TAG, "deploy crashed: " + t);
            r.stage = "EXCEPTION";
            r.message = "部署异常：" + safe(t);
            return finish(r, t0, cb);
        } finally {
            try {
                ftp.close();
            } catch (Throwable ignore) {
            }
            TaskLock.release();
        }
    }

    /* ---------------- 一键还原 ---------------- */

    public static Result restore(Context ctx, String host, int port, Callback cb) {
        return restore(ctx, host, port, cb, "all");
    }

    /**
     * 真实回滚：停进程 → 删投送文件 → 还原 p7boot.sh → 处理 srboot.sh 自启 → 清 rc.local → 回读终检。
     *
     * scenario=all：SR 链路 + 小地图链路全部还原
     * scenario=sr ：只还原 SR；小地图若仍在部署，把 srboot.sh 改写成只含小地图拉起块，地图继续可用
     * scenario=mm ：只还原小地图（委托 MmDeployer，SR 脚本与自启不动）
     *
     * 每一步都回读校验；任一步不通过即 ok=false，并把失败环节写入 stage / message，
     * 禁止"删了几个文件就报成功"。
     */
    public static Result restore(Context ctx, String host, int port, Callback cb, String scenario) {
        return restore(ctx, host, port, cb, scenario, false);
    }

    public static Result restore(Context ctx, String host, int port, Callback cb, String scenario, boolean force) {
        if ("mm".equals(scenario)) return restoreMm(ctx, host, cb);

        Result r = new Result();
        long t0 = System.currentTimeMillis();
        r.host = host;
        r.scenario = "all".equals(scenario) ? "all" : "sr";
        final boolean withMm = "all".equals(r.scenario);
        if (!gateOn(ctx)) {
            r.stage = "GATE";
            r.message = "车友方案灰度开关未开启（sr_cheji_enable=false）";
            r.totalMs = System.currentTimeMillis() - t0;
            return r;
        }
        StringBuilder lockWhy2 = new StringBuilder();
        if (!TaskLock.acquire("一键还原", force, lockWhy2)) {
            r.stage = "BUSY";
            r.message = lockWhy2.toString();
            r.totalMs = System.currentTimeMillis() - t0;
            return r;
        }
        FtpChannel ftp = new FtpChannel(host, port);
        try {
            /* 1) 通道：30510 才能停进程 / 删目录 / 改 rc.local */
            step(cb, 1, "检测通道", host, true);
            boolean rpcOk = SrRpcClient.probeTcp(host, SrRpcClient.RPC_PORT, 800);
            r.channel = rpcOk ? CHANNEL_30510 : CHANNEL_FTP;
            r.add(rpcOk ? "30510 可用：进程与目录清理走 shell"
                    : "✗ 30510 不可用：只能 FTP 删文件，进程停不掉，还原将判定失败");

            /* 2) 停进程 */
            step(cb, 2, "停止进程", withMm ? "SR + 小地图" : "SR", true);
            if (rpcOk) {
                rpcOut(host, killAllCmd2(withMm) + "sleep 1");
                String au = rpcOut(host, procAuditCmd2(withMm));
                r.procCount = countOf(au, "SRPROC_");
                r.mmProcCount = withMm ? countOf(au, "MMPROC_") : 0;
                r.add(((r.procCount == 0 && r.mmProcCount == 0) ? "✓ " : "✗ ")
                        + "残留进程 SR=" + r.procCount + " 小地图=" + r.mmProcCount);
            } else {
                r.procCount = -1;
                r.mmProcCount = -1;
            }

            /* 3) 删投送文件与运行态 */
            step(cb, 3, "删除投送文件", LOCAL_DIR, true);
            boolean filesGone;
            if (rpcOk) {
                String out = rpcOut(host, "sh " + LOCAL_DIR + "/srbootuninstall.sh >/dev/null 2>&1; "
                        + rmAllCmd2(withMm)
                        + "; if [ -e " + LOCAL_DIR + "/srboot.sh ]; then echo SR_STILL; else echo SR_GONE; fi; "
                        + "echo DIRCNT_$(ls " + LOCAL_DIR + " 2>/dev/null | wc -l)");
                filesGone = out.contains("SR_GONE");
                r.dirCount = countOf(out, "DIRCNT_");
                if (r.dirCount > 0) {
                    String left = rpcOut(host, "ls -1 " + LOCAL_DIR + " 2>/dev/null");
                    r.add("目录仍有 " + r.dirCount + " 项：" + oneLine(left));
                }
            } else {
                filesGone = ftpDelAll(ftp, withMm, r);
                r.dirCount = filesGone ? 0 : -1;
            }
            r.filesGone = filesGone;
            r.add((filesGone ? "✓ " : "✗ ") + "SR 投送文件"
                    + (filesGone ? "已删除" : "删除不完整")
                    + (r.dirCount >= 0 ? "，目录剩余 " + r.dirCount + " 项" : ""));

            /* 4) 还原 p7boot.sh（有备份用备份，无备份按行剥离，回读确认） */
            step(cb, 4, "还原 p7boot.sh", P7BOOT, true);
            r.p7bootMark = restoreP7Boot(ftp, r);

            /* 5) srboot.sh 自启处理 */
            step(cb, 5, "处理 srboot.sh", MARK, true);
            r.srbootGone = handleSrboot(ftp, r);

            /* 6) rc.local 自启行 */
            step(cb, 6, "清理 rc.local", RC_LOCAL, true);
            if (rpcOk) {
                String rcOut = rpcOut(host, rcRemoveCmd());
                r.rcCount = countOf(rcOut, "RCCNT_");
                r.add((r.rcCount <= 0 ? "✓ " : "✗ ") + "rc.local 自启行 " + r.rcCount + " 处");
            } else {
                r.rcCount = -1;
            }
            r.rcOk = r.rcCount == 0;

            /* 7) 回读终检：文件 / 进程 / 自启三项都要干净 */
            step(cb, 7, "回读终检", "文件/进程/自启", true);
            if (rpcOk) {
                String fin = rpcOut(host, "echo DIRCNT_$(ls " + LOCAL_DIR + " 2>/dev/null | wc -l); "
                        + "echo SREXIST_$( [ -e " + LOCAL_DIR + "/srboot.sh ] && echo 1 || echo 0 ); "
                        + "echo MMI_$( [ -e " + LOCAL_DIR + "/mmstream.sh ] && echo 1 || echo 0 ); "
                        + "echo RCCNT_$(grep -c '" + MARK + "' " + RC_LOCAL + " 2>/dev/null); "
                        + procAuditCmd2(withMm));
                int dirCnt = countOf(fin, "DIRCNT_");
                int srExist = countOf(fin, "SREXIST_");
                int mmExist = countOf(fin, "MMI_");
                int rcCnt = countOf(fin, "RCCNT_");
                int srProc = countOf(fin, "SRPROC_");
                int mmProc = countOf(fin, "MMPROC_");
                if (dirCnt >= 0) r.dirCount = dirCnt;
                if (rcCnt >= 0) r.rcCount = rcCnt;
                if (srProc >= 0) r.procCount = srProc;
                if (mmProc >= 0) r.mmProcCount = withMm ? mmProc : 0;
                r.filesGone = srExist == 0;
                if (withMm) r.mmGone = mmExist == 0;
                else r.mmGone = true;
                r.add("终检：目录 " + r.dirCount + " 项 / srboot.sh " + (srExist == 1 ? "仍在" : "已删")
                        + " / mmstream.sh " + (mmExist == 1 ? "仍在" : "已删")
                        + " / SR 进程 " + r.procCount + " / 小地图进程 " + r.mmProcCount
                        + " / rc 自启行 " + r.rcCount);
            } else {
                r.filesGone = !ftpExists(ftp, FTP_DIR + "/srboot.sh");
                if (withMm) r.mmGone = !ftpExists(ftp, FTP_DIR + "/mmstream.sh");
                else r.mmGone = true;
                r.add("终检（FTP 回读）：srboot.sh " + (r.filesGone ? "已删" : "仍在")
                        + " / mmstream.sh " + (r.mmGone ? "已删" : "仍在"));
            }

            StringBuilder fail = new StringBuilder();
            if (!r.filesGone) fail.append("投送文件残留（目录 ").append(r.dirCount).append(" 项）；");
            if (r.procCount > 0) fail.append("SR 进程未停（").append(r.procCount).append(" 个）；");
            if (withMm && r.mmProcCount > 0) fail.append("小地图进程未停（").append(r.mmProcCount).append(" 个）；");
            if (r.procCount < 0) fail.append("进程状态未知（30510 不可用）；");
            if (r.rcCount > 0) fail.append("rc.local 自启行残留（").append(r.rcCount).append(" 处）；");
            if (!rpcOk) fail.append("rc.local 未清理（30510 不可用）；");
            if (r.p7bootMark) fail.append("p7boot.sh 自启入口残留；");
            if (!r.srbootGone) fail.append("srboot.sh 自启处理失败；");
            if (withMm && !r.mmGone) fail.append("小地图脚本残留；");

            r.needReboot = true;
            if (fail.length() == 0) {
                r.ok = true;
                r.stage = "DONE";
                r.message = "已还原：" + ("all".equals(r.scenario) ? "SR 与小地图" : "SR")
                        + "进程已停、投送文件已删、" + ("all".equals(r.scenario) ? "" : "srboot.sh 已改写为仅小地图；")
                        + "p7boot.sh 与 rc.local 自启入口已清理（重启后仍生效）";
            } else {
                r.ok = false;
                r.stage = "VERIFY";
                r.message = "还原不完整：" + fail.toString();
            }
            return finish(r, t0, cb);
        } catch (Throwable t) {
            Log.w(TAG, "restore crashed: " + t);
            r.stage = "EXCEPTION";
            r.message = "还原异常：" + safe(t);
            return finish(r, t0, cb);
        } finally {
            try {
                ftp.close();
            } catch (Throwable ignore) {
            }
            TaskLock.release();
        }
    }

    /** 只还原小地图：委托 MmDeployer（停 mm 进程 + 删 mm 脚本 + 剥离自启块），SR 链路保持不动 */
    private static Result restoreMm(Context ctx, String host, Callback cb) {
        Result r = new Result();
        long t0 = System.currentTimeMillis();
        r.host = host;
        r.channel = CHANNEL_FTP;
        r.scenario = "mm";
        r.needReboot = true;
        MmDeployer.Result mr = MmDeployer.restore(ctx);
        r.ok = mr != null && mr.ok;
        r.stage = r.ok ? "DONE" : ("MM_" + (mr == null ? "NULL" : mr.stage));
        r.message = mr == null ? "小地图还原无结果" : mr.msg;
        if (mr != null) {
            r.filesGone = mr.fileGone;
            r.mmGone = mr.fileGone && mr.bootBlockGone;
            r.procCount = mr.procAlive ? 1 : 0;
            r.mmProcCount = r.procCount;
            r.srbootGone = true;
            for (String s : mr.log) r.add(s);
        }
        step(cb, 0, r.ok ? "完成" : ("失败 · " + r.stage), r.message, r.ok);
        r.add((r.ok ? "RESULT OK：" : "RESULT FAIL：") + r.message);
        r.totalMs = System.currentTimeMillis() - t0;
        return r;
    }

    /* ---------------- 还原辅助（全部带回读校验） ---------------- */

    /** 30510 可用时的删除命令：SR 文件 + 小地图文件 + pid/port/日志/状态目录，最后尝试 rmdir */
    static String rmAllCmd2(boolean withMm) {
        StringBuilder b = new StringBuilder(768);
        b.append(rmAllCmd());
        if (withMm) {
            b.append("; rm -f ").append(LOCAL_DIR).append("/mmframe.sh ")
                    .append(LOCAL_DIR).append("/mmstream.sh ")
                    .append(LOCAL_DIR).append("/mmstream.pid ")
                    .append(LOCAL_DIR).append("/mmstream.out ")
                    .append(LOCAL_DIR).append("/mmframe.err ")
                    .append(LOCAL_DIR).append("/srboot.sh.mmbak ")
                    .append(LOCAL_DIR).append("/srboot.sh.srchejibak")
                    .append("; rm -rf ").append(MmDeployer.STATE_DIR);
        }
        b.append("; rmdir ").append(LOCAL_DIR).append(" 2>/dev/null");
        return b.toString();
    }

    /** 杀进程（可选含小地图）：模式串拆开写，避免把执行本命令的 sh 自己匹配进来杀掉 */
    static String killAllCmd2(boolean withMm) {
        if (!withMm) return killAllCmd();
        return killAllCmd()
                + "me=$$; pa=$PPID; for d in /proc/[0-9]*; do p=${d#/proc/}; "
                + "case \"$p\" in \"$me\"|\"$pa\") continue;; esac; "
                + "c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); "
                + "case \"$c\" in *\"mmstream\".sh*|*\"mmframe\".sh*|*\"sr\"\"bridge\"*) kill -9 $p 2>/dev/null;; esac; "
                + "done; ";
    }

    /** 进程回读：SRPROC_n（SR 链路）+ MMPROC_n（小地图/桥） */
    static String procAuditCmd2(boolean withMm) {
        if (!withMm) return procAuditCmd();
        return procAuditCmd()
                + "; me=$$; pa=$PPID; m=0; for d in /proc/[0-9]*; do p=${d#/proc/}; "
                + "case \"$p\" in \"$me\"|\"$pa\") continue;; esac; "
                + "c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); "
                + "case \"$c\" in *\"mmstream\".sh*|*\"mmframe\".sh*|*\"sr\"\"bridge\"*) m=$((m+1));; esac; "
                + "done; echo MMPROC_$m";
    }

    /** 30510 不可用时的兜底：逐个 FTP DELE，再回读 SIZE 确认真的没了 */
    private static boolean ftpDelAll(FtpChannel ftp, boolean withMm, Result r) {
        List<String> todo = new ArrayList<>(32);
        for (String n : FILES) todo.add(FTP_DIR + "/" + n);
        String[] runtime = {"port", "srmon.on", "srfwd.pid", "srfwd_sh.pid", "srwatch.pid", ".dbus_env", ".wtest"};
        for (String n : runtime) todo.add(FTP_DIR + "/" + n);
        if (withMm) {
            todo.add(FTP_DIR + "/mmframe.sh");
            todo.add(FTP_DIR + "/mmstream.sh");
            todo.add(FTP_DIR + "/mmstream.pid");
            todo.add(FTP_DIR + "/srboot.sh.mmbak");
        }
        int gone = 0;
        for (String path : todo) {
            try {
                ensureFtp(ftp);
                boolean del = ftp.del(path);
                long sz = -1L;
                try {
                    sz = ftp.size(path);
                } catch (Throwable ignore) {
                }
                if (sz < 0) {
                    gone++;
                } else {
                    r.add("✗ " + path + " 仍在（del=" + del + " size=" + sz + "）");
                }
            } catch (Throwable t) {
                r.add("✗ 删除 " + path + " 异常：" + safe(t));
            }
        }
        r.add("FTP 删除 " + gone + "/" + todo.size());
        return gone == todo.size();
    }

    /**
     * 还原 p7boot.sh：优先用 srchejibak 备份回写，无备份则按行剥离；
     * 回读确认不残留 MARK 与旧注释标记，残留即返回 true（表示仍脏）。
     */
    private static boolean restoreP7Boot(FtpChannel ftp, Result r) {
        try {
            ensureFtp(ftp);
            byte[] cur = null;
            try {
                cur = ftp.retr(P7BOOT);
            } catch (IOException ignore) {
            }
            byte[] bak = null;
            try {
                long bs = ftp.size(P7BOOT_BAK);
                if (bs > 0) bak = ftp.retr(P7BOOT_BAK);
            } catch (Throwable ignore) {
            }
            if (cur == null || cur.length == 0) {
                r.add("p7boot.sh 未取到，视为无自启残留");
                return false;
            }
            String txt = new String(cur, UTF8);
            boolean dirty = txt.contains(MARK) || txt.contains("SR 链路开机自启");
            if (!dirty) {
                r.add("p7boot.sh 无 SR 自启入口，无需改写");
                return false;
            }
            byte[] target = (bak != null && bak.length > 0) ? bak : stripAutostart(txt).getBytes(UTF8);
            ftp.stor(P7BOOT, target);
            byte[] nb = ftp.retr(P7BOOT);
            String nt = nb == null ? "" : new String(nb, UTF8);
            boolean clean = !nt.contains(MARK) && !nt.contains("SR 链路开机自启");
            r.add(clean ? ("✓ 已还原 p7boot.sh"
                    + (bak != null && bak.length > 0 ? "（备份回写，" + bak.length + "B）" : "（按行剥离）"))
                    : "✗ p7boot.sh 仍有 SR 自启入口");
            return !clean;
        } catch (Throwable t) {
            r.add("✗ p7boot.sh 还原失败：" + safe(t));
            return true;
        }
    }

    /**
     * srboot.sh 处理：
     *   all → 删除 srboot.sh 与其备份，回读 SIZE<0 确认
     *   sr 且小地图仍部署 → 重写为只含小地图拉起块，回读确认含 BOOT_MARK 且无 SR 拉起
     */
    private static boolean handleSrboot(FtpChannel ftp, Result r) {
        boolean mmDeployed = ftpExists(ftp, FTP_DIR + "/mmstream.sh");
        if (mmDeployed && !"all".equals(r.scenario)) {
            try {
                ensureFtp(ftp);
                byte[] cur = null;
                try {
                    cur = ftp.retr(FTP_DIR + "/srboot.sh");
                } catch (IOException ignore) {
                }
                String src = cur == null ? "" : new String(cur, UTF8);
                ftp.stor(FTP_DIR + "/srboot.sh", MmDeployer.mmOnlyBoot(src).getBytes(UTF8));
                byte[] nb = ftp.retr(FTP_DIR + "/srboot.sh");
                String nt = nb == null ? "" : new String(nb, UTF8);
                boolean ok = nt.contains(MmDeployer.BOOT_MARK) && !nt.contains("srstream.sh");
                r.add(ok ? "✓ srboot.sh 已改写为仅拉起小地图（地图继续可用，SR 链路已独立还原）"
                        : "✗ srboot.sh 改写后小地图拉起块缺失");
                return ok;
            } catch (Throwable t) {
                r.add("✗ srboot.sh 改写失败：" + safe(t));
                return false;
            }
        }
        String[] targets = {
                FTP_DIR + "/srboot.sh",
                FTP_DIR + "/srboot.sh.mmbak",
                FTP_DIR + "/srboot.sh.srchejibak"
        };
        boolean gone = true;
        for (String path : targets) {
            try {
                ensureFtp(ftp);
                ftp.del(path);
                long sz = -1L;
                try {
                    sz = ftp.size(path);
                } catch (Throwable ignore) {
                }
                if (sz >= 0) {
                    gone = false;
                    r.add("✗ " + path + " 仍存在（size=" + sz + "）");
                }
            } catch (Throwable t) {
                if (ftpExists(ftp, path)) {
                    gone = false;
                    r.add("✗ 删除 " + path + " 失败：" + safe(t));
                }
            }
        }
        r.add(gone ? "✓ srboot.sh 与自启备份已删除" : "✗ srboot.sh 删除不完整");
        return gone;
    }

    private static void ensureFtp(FtpChannel ftp) throws IOException {
        if (!ftp.isOpen()) ftp.open(FTP_OPEN_TIMEOUT_MS);
        ftp.setDataTimeout(FTP_DATA_TIMEOUT_MS);
    }

    private static boolean ftpExists(FtpChannel ftp, String remote) {
        try {
            ensureFtp(ftp);
            return ftp.size(remote) >= 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 部署自检（不写仪表，仅校验包内资产） */
    /* ---------------- v2.2.16：仪表诊断（一键取证，供截图反馈） ---------------- */

    public static Result diagnose(Context ctx, String host, int port) {
        Result r = new Result();
        long t0 = System.currentTimeMillis();
        r.host = host;
        r.stage = "DIAG";
        r.channel = CHANNEL_FTP;
        FtpChannel ftp = new FtpChannel(host, port);
        try {
            r.add("===== 仪表诊断 " + host + " =====");
            r.add("探活 2221(FTP)=" + (SrRpcClient.probeTcp(host, port, 800) ? "开" : "不通")
                    + " ｜ 30510(RPC)=" + (SrRpcClient.probeTcp(host, SrRpcClient.RPC_PORT, 800) ? "开" : "不通")
                    + " ｜ 7000(抓帧)=" + (SrRpcClient.probeTcp(host, RECV_PORT, 800) ? "开" : "不通"));
            ftp.open(8000);
            r.add("FTP 连接成功：" + trim(ftp.lastResponse()));
            diagList(ftp, r, ".", "/data");
            diagList(ftp, r, "sr", "/data/sr");
            diagSizes(ftp, r, "sr", "/data/sr");
            long p7 = diagFile(ftp, r, P7BOOT, "/data/p7assist/p7boot.sh");
            long sr = diagFile(ftp, r, SRBOOT_REL, MARK);
            r.ok = sr > 0;
            if (sr > 0) {
                r.message = "诊断完成：/data/sr/srboot.sh 存在，SIZE=" + sr + "（可继续部署小地图）";
            } else {
                r.message = "诊断完成：/data/sr/srboot.sh 不存在或不可读（SIZE=" + sr
                        + "），SR 链路确实未落地；上方 LIST /data 与 /data/sr 清单为仪表真实内容";
            }
            r.add("p7boot.sh SIZE=" + p7 + " ｜ srboot.sh SIZE=" + sr);
        } catch (Throwable t) {
            r.stage = "DIAG_FTP";
            r.message = "诊断失败（FTP 层）：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse());
            r.add(r.message);
        } finally {
            try {
                ftp.close();
            } catch (Throwable ignore) {
            }
            r.totalMs = System.currentTimeMillis() - t0;
        }
        return r;
    }

    private static void diagList(FtpChannel ftp, Result r, String remoteDir, String label) {
        try {
            java.util.List<String> ls = ftp.list(remoteDir);
            r.add("--- LIST " + label + " → 应答码 " + ftp.lastCode() + "，共 " + ls.size() + " 行 ---");
            if (ls.isEmpty()) {
                r.add("  （空目录）");
            }
            for (int i = 0; i < ls.size() && i < 40; i++) {
                r.add("  " + ls.get(i));
            }
            if (ls.size() > 40) {
                r.add("  ... 其余 " + (ls.size() - 40) + " 行省略 ...");
            }
        } catch (Throwable t) {
            r.add("--- LIST " + label + " 失败：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse()) + " ---");
        }
    }

    /** 列出目录下每个文件的真实 SIZE（逐个 SIZE 命令，失败保留原始应答） */
    private static void diagSizes(FtpChannel ftp, Result r, String remoteDir, String label) {
        r.add("--- 逐文件 SIZE " + label + " ---");
        try {
            java.util.List<String> ls = ftp.list(remoteDir);
            int cnt = 0;
            for (String line : ls) {
                String name = listName(line);
                if (name.isEmpty() || ".".equals(name) || "..".equals(name)) continue;
                long sz = -1;
                String note = "";
                try {
                    sz = ftp.size(remoteDir + "/" + name);
                    if (sz < 0) note = " ｜ 应答：" + trim(ftp.lastResponse());
                } catch (Throwable t) {
                    note = " ｜ 异常：" + safe(t);
                }
                r.add("  " + name + "  SIZE=" + (sz < 0 ? "读取失败" : (sz + " 字节")) + note);
                cnt++;
                if (cnt >= 40) {
                    r.add("  ... 条目过多，其余省略 ...");
                    break;
                }
            }
            if (cnt == 0) r.add("  （目录为空或无法解析 LIST 行）");
        } catch (Throwable t) {
            r.add("  逐文件 SIZE 失败：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse()));
        }
    }

    /** 从 LIST 行里取文件名（兼容 Unix 风格 9 列与简单 2 列） */
    private static String listName(String line) {
        if (line == null) return "";
        String s = line.trim();
        if (s.isEmpty()) return "";
        String[] parts = s.split("\\s+");
        if (parts.length == 0) return "";
        return parts[parts.length - 1];
    }

    private static long diagFile(FtpChannel ftp, Result r, String remote, String label) {
        long sz = -1L;
        try {
            sz = ftp.size(remote);
        } catch (Throwable t) {
            r.add("SIZE " + label + " 异常：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse()));
            return -1L;
        }
        r.add("文件 " + label + " → SIZE=" + sz + (sz <= 0 ? "（不存在或不可读）" : ""));
        if (sz <= 0) {
            return sz;
        }
        try {
            byte[] b = ftp.retr(remote);
            String txt = new String(b, java.nio.charset.StandardCharsets.ISO_8859_1);
            String[] ln = txt.split("\n");
            int from = Math.max(0, ln.length - 20);
            r.add("  ---- " + label + " 尾部 " + (ln.length - from) + "/" + ln.length + " 行 ----");
            for (int i = from; i < ln.length; i++) {
                r.add("  | " + ln[i].replace("\r", ""));
            }
        } catch (Throwable t) {
            r.add("  RETR " + label + " 失败：" + safe(t) + " ｜ 原始应答：" + trim(ftp.lastResponse()));
        }
        return sz;
    }

    private static String trim(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() > 160 ? t.substring(0, 160) + "..." : t;
    }

    public static Result inspect(Context ctx) {
        Result r = new Result();
        r.host = "-";
        r.stage = "INSPECT";
        int okCnt = 0;
        for (String name : FILES) {
            try {
                byte[] b = readAsset(ctx, name);
                if ("srfwd".equals(name)) {
                    r.srfwdSize = b.length;
                    r.srfwdSha256 = sha256OrEmpty(b);
                }
                if (b.length > 0) {
                    okCnt++;
                    r.add("✓ " + name + " " + b.length + "B");
                } else {
                    r.add("✗ " + name + " 空文件");
                }
            } catch (IOException e) {
                r.add("✗ " + name + " 读取失败：" + safe(e));
            }
        }
        r.filesOk = okCnt;
        r.ok = okCnt == FILES.length && r.srfwdSize == SRFWD_SIZE;
        r.message = r.ok ? "包内资产完整（" + okCnt + "/" + FILES.length + "）"
                : "包内资产异常（" + okCnt + "/" + FILES.length + "，srfwd " + r.srfwdSize + "B）";
        return r;
    }

    /* ---------------- 仪表 shell 命令 ---------------- */

    /** 按 /proc/PID/cmdline 精确匹配 argv 杀进程；仪表 ps 不输出完整命令行，不能用 ps|grep */
    static String killAllCmd() {
        String scripts = scriptArgPattern();
        return "me=$$; pa=$PPID; for d in /proc/[0-9]*; do "
                + "p=${d#/proc/}; case \"$p\" in \"$me\"|\"$pa\") continue;; esac; "
                + "a=$(tr '\\0' '\\n' < $d/cmdline 2>/dev/null | sed -n '2p'); "
                + "case \"$a\" in " + scripts + ") kill -9 $p 2>/dev/null;; esac; "
                + "c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); "
                + "case \"$c\" in \"" + LOCAL_DIR + "/srfwd \"*) kill -9 $p 2>/dev/null;; esac; "
                + "done; ";
    }

    static String procAuditCmd() {
        String scripts = scriptArgPattern();
        return "me=$$; pa=$PPID; n=0; for d in /proc/[0-9]*; do "
                + "p=${d#/proc/}; case \"$p\" in \"$me\"|\"$pa\") continue;; esac; "
                + "a=$(tr '\\0' '\\n' < $d/cmdline 2>/dev/null | sed -n '2p'); "
                + "case \"$a\" in " + scripts + ") n=$((n+1));; esac; "
                + "c=$(tr '\\0' ' ' < $d/cmdline 2>/dev/null); "
                + "case \"$c\" in \"" + LOCAL_DIR + "/srfwd \"*) n=$((n+1));; esac; "
                + "done; echo SRPROC_$n";
    }

    private static String scriptArgPattern() {
        StringBuilder sb = new StringBuilder(128);
        for (int i = 0; i < SCRIPTS_FOR_KILL.length; i++) {
            if (i > 0) sb.append('|');
            sb.append(SCRIPTS_FOR_KILL[i]);
        }
        return sb.toString();
    }

    static String rmAllCmd() {
        StringBuilder b = new StringBuilder(512);
        b.append("rm -f ").append(LOCAL_DIR).append("/.wtest ")
                .append(LOCAL_DIR).append("/port ")
                .append(LOCAL_DIR).append("/srmon.on ")
                .append(LOCAL_DIR).append("/.g.* ")
                .append(LOCAL_DIR).append("/.dbus_env ")
                .append(LOCAL_DIR).append("/srfwd.pid ")
                .append(LOCAL_DIR).append("/srfwd_sh.pid ")
                .append(LOCAL_DIR).append("/srwatch.pid");
        for (String name : FILES) {
            b.append(' ').append(LOCAL_DIR).append('/').append(name);
        }
        b.append("; rm -rf ").append(LOCAL_DIR).append("/log");
        b.append("; rmdir ").append(LOCAL_DIR).append(" 2>/dev/null");
        return b.toString();
    }

    /** rc.local 追加自启行（幂等，临时 remount rw），输出 RCCNT_n */
    static String rcInstallCmd() {
        String line = BOOT_LINE.replace("\"", "\\\"");
        return "if [ -f " + RC_LOCAL + " ]; then "
                + "mount -o remount,rw / 2>/dev/null; "
                + "grep -q '" + MARK + "' " + RC_LOCAL + " 2>/dev/null "
                + "|| { if [ -s " + RC_LOCAL + " ] && [ -n \"$(tail -c 1 " + RC_LOCAL + " 2>/dev/null)\" ]; then "
                + "printf '\\n' >> " + RC_LOCAL + "; fi; "
                + "printf '%s\\n' \"" + line + "\" >> " + RC_LOCAL + "; }; "
                + "sync; mount -o remount,ro / 2>/dev/null; "
                + "echo \"RCCNT_$(grep -c '" + MARK + "' " + RC_LOCAL + " 2>/dev/null)\"; "
                + "else echo RC_MISSING; echo RCCNT_0; fi";
    }

    /** rc.local 移除自启行（幂等），输出 RCCNT_n */
    static String rcRemoveCmd() {
        String tmp = RC_LOCAL + ".srtmp";
        return "if [ -f " + RC_LOCAL + " ]; then "
                + "mount -o remount,rw / 2>/dev/null; "
                + "if grep -q '" + MARK + "' " + RC_LOCAL + " 2>/dev/null; then "
                + "grep -v '" + MARK + "' " + RC_LOCAL + " > " + tmp + " 2>/dev/null "
                + "&& cat " + tmp + " > " + RC_LOCAL + "; rm -f " + tmp + "; fi; "
                + "sync; mount -o remount,ro / 2>/dev/null; "
                + "echo \"RCCNT_$(grep -c '" + MARK + "' " + RC_LOCAL + " 2>/dev/null)\"; "
                + "else echo RCCNT_0; fi";
    }

    /** 删除文本中所有含自启标记的行（含历史两行格式的旧标记） */
    static String stripAutostart(String txt) {
        if (txt == null) return "";
        String[] lines = txt.split("\n", -1);
        StringBuilder sb = new StringBuilder(txt.length());
        for (String line : lines) {
            if (line.contains(MARK)) continue;
            if (line.contains("SR 链路开机自启")) continue;
            sb.append(line).append('\n');
        }
        String out = sb.toString();
        while (out.endsWith("\n\n")) out = out.substring(0, out.length() - 1);
        return out;
    }

    /* ---------------- 工具 ---------------- */

    private static void rollbackBoot(FtpChannel ftp, byte[] bootBak, Result r) {
        if (bootBak == null || bootBak.length == 0) return;
        try {
            ftp.stor(P7BOOT, bootBak);
            r.add("已回滚 p7boot.sh 原文");
        } catch (IOException e2) {
            r.add("回滚也失败，p7boot.sh 可能不完整：" + safe(e2));
        }
    }

    private static Result finish(Result r, long t0, Callback cb) {
        r.totalMs = System.currentTimeMillis() - t0;
        step(cb, 0, r.ok ? "完成" : ("失败 · " + r.stage), r.message, r.ok);
        r.add((r.ok ? "RESULT OK：" : "RESULT FAIL：") + r.message);
        return r;
    }

    private static void step(Callback cb, int no, String name, String detail, boolean ok) {
        if (cb == null) return;
        try {
            cb.onStep(no, name, detail, ok);
        } catch (Throwable ignore) {
        }
    }

    private static SrRpcClient.RpcResult rpc(String host, String cmd) {
        try {
            return SrRpcClient.exec(host, cmd, RPC_TIMEOUT_MS);
        } catch (Throwable t) {
            return SrRpcClient.RpcResult.fail(String.valueOf(t));
        }
    }

    private static String rpcOut(String host, String cmd) {
        SrRpcClient.RpcResult r = rpc(host, cmd);
        return r == null ? "" : (r.output == null ? "" : r.output);
    }

    static int countOf(String out, String prefix) {
        if (out == null) return -1;
        int i = out.indexOf(prefix);
        if (i < 0) return -1;
        int j = i + prefix.length();
        int k = j;
        while (k < out.length() && Character.isDigit(out.charAt(k))) k++;
        if (k == j) return -1;
        try {
            return Integer.parseInt(out.substring(j, k));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String brief(SrRpcClient.RpcResult r) {
        if (r == null) return "(null)";
        return (r.ok ? "ok" : "fail") + " " + oneLine(r.output) + (r.error == null ? "" : " / " + r.error);
    }

    private static String oneLine(String s) {
        if (s == null) return "(无输出)";
        String t = s.trim().replace("\r", "");
        int nl = t.indexOf('\n');
        if (nl > 0) t = t.substring(0, nl) + " …";
        if (t.length() > 180) t = t.substring(0, 180) + "…";
        return t.isEmpty() ? "(无输出)" : t;
    }

    static String sha256OrEmpty(byte[] data) {
        try {
            return SrRpcClient.sha256Hex(data);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String safe(Throwable t) {
        if (t == null) return "unknown";
        String m = String.valueOf(t.getMessage());
        return t.getClass().getSimpleName() + (m.isEmpty() ? "" : ": " + m);
    }

    public static String jsonEsc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) sb.append(' ');
                    else sb.append(c);
            }
        }
        return sb.toString();
    }
}
