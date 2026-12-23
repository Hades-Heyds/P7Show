package com.show.p7;

import android.content.Context;
import android.util.Log;
import android.webkit.JavascriptInterface;

import com.xpeng.p7show.FtpChannel;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 仪表黑屏 FTP 急救桥（window.AndroidSrRescueBridge）—— v2.2.7 热修专用。
 *
 * <p><b>为什么需要它：</b>v2.2.7 遗留的 P7Show 自愈链路每 60s 经 30510 执行
 * {@code sh /data/p7assist/probe/srboot.sh}。仪表 {@code ps} 不输出完整 cmdline，
 * "已在运行就跳过"的判活永远失败，于是每 60s 净增一个取数进程，D-Bus 挤满 +
 * 30510 堵死 → 仪表黑屏、Linux 起不来。</p>
 *
 * <p><b>为什么走 FTP：</b>30510 一旦堵死，所有 exec 通道（p7assistctl / 短命令出口
 * s/u/rs/rm/ca）全部失效，FTP 2221 是唯一还活着的通道。而且 FTP <b>只能读和覆盖、
 * 不能 DELE、不能 SITE CHMOD</b>，恰好逼出一套最安全的改法：</p>
 *
 * <pre>
 *   覆盖写（STOR）同一路径 → inode / 权限 / SELinux 标签全部保持不变
 *   自启行照旧指向该脚本 → 脚本一执行就 exit 0 → 整条链路被废，但开机链不被破坏
 * </pre>
 *
 * <p><b>为什么不写 p7boot.sh / rc.local / p7setup.sh：</b>这三个脚本走 FTP 写回会变成
 * 644。若由 boot 直接执行，下次开机仪表<b>彻底起不来</b>，比黑屏更糟。本类在代码层
 * 用 {@link #WRITE_ALLOW} 硬白名单封死，任何非白名单路径一律拒绝写入，不依赖上层参数校验。</p>
 *
 * <p><b>为什么不碰 sr/srboot.sh：</b>{@code /data/sr/srboot.sh} 是<b>新版车友方案 SR 的
 * 正常运行入口</b>。把它空壳化等于把新 SR 一起停掉，属于误伤。默认动作
 * {@link #disarm(String)} 传 "legacy" 只清 v2.2.7 的 probe 残留；要连新 SR 一起停，
 * 必须显式传 "all" 并由前端做二次确认。</p>
 *
 * <p><b>先读后写：</b>每个目标都先 RETR 留档到 App 私有目录，<b>备份失败立即中止该项写入</b>，
 * 绝不出现"备份没成但文件已被覆盖"的不可逆状态。备份后可随时 {@link #rollback()} 原样还原。</p>
 */
public class SrRescueBridge {

    private static final String TAG = "SrRescueBridge";

    /* ------------------------------------------------------------------ */
    /* 通道参数（与 FtpChannel 默认值一致，写死避免被 UI 误改）             */
    /* ------------------------------------------------------------------ */

    private static final String FTP_HOST = FtpChannel.DEFAULT_HOST;   // 172.20.1.40
    private static final int FTP_PORT = FtpChannel.DEFAULT_PORT;      // 2221

    private static final int OPEN_TIMEOUT_MS = 6000;
    private static final int DATA_TIMEOUT_MS = 15000;

    /* ------------------------------------------------------------------ */
    /* 远端路径（FTP 根为 /data，chroot，故均省略 /data 前缀）              */
    /* ------------------------------------------------------------------ */

    /** v2.2.7 自愈链路入口：30510 每 60s 执行它 —— 黑屏元凶 */
    private static final String R_PROBE_SRBOOT = "p7assist/probe/srboot.sh";
    /** 新版车友方案 SR 入口：正常运行中就是这个，默认不动 */
    private static final String R_SR_SRBOOT = "sr/srboot.sh";
    /** 新版 SR 存活看门狗：存在 + srfwd 缺失时走 ps|grep 判活，每 30s 拉起新进程 */
    private static final String R_SR_WATCH = "sr/srwatch.sh";
    /** 新版 SR 常驻转发二进制：判断 srwatch 是否会误判活的关键 */
    private static final String R_SR_FWD = "sr/srfwd";
    /** 开机脚本：只读分析，永不写入 */
    private static final String R_P7BOOT = "p7boot.sh";
    /** 开机脚本：只读分析，永不写入 */
    private static final String R_RCLOCAL = "rc.local";
    /** 部署脚本：只读分析，永不写入 */
    private static final String R_P7SETUP = "p7setup.sh";

    /**
     * 写入硬白名单。<b>代码级唯一放行表</b>，不在表内的路径一律拒绝，
     * 包括 p7boot.sh / rc.local / p7setup.sh —— 这三个一旦被 FTP 写成 644，
     * 下次开机仪表起不来。
     */
    private static final String[] WRITE_ALLOW = { R_PROBE_SRBOOT, R_SR_SRBOOT, R_SR_WATCH };

    /** 空壳脚本：任何 shell 执行到它都立即成功退出，链路被废但开机链完好 */
    private static final byte[] NOOP_BYTES =
            "#!/bin/sh\n# disabled by P7Show SR rescue (v2.2.7 hotfix)\nexit 0\n"
                    .getBytes(StandardCharsets.UTF_8);

    /** 单次读取上限，防止误读大二进制把内存打爆（srfwd 是二进制，只查大小不读内容） */
    private static final int MAX_TEXT_READ = 512 * 1024;

    private static final String BACKUP_DIR = "sr_rescue_backups";

    private final Context ctx;

    /** 串行闸门：同一时刻只允许一个急救动作，避免连点重复覆盖 */
    private static final AtomicBoolean BUSY = new AtomicBoolean(false);

    public SrRescueBridge(Context ctx) {
        this.ctx = ctx;
    }

    /** beta38：按配置打开仪表 FTP（不再用 FtpChannel 默认 172.20.1.40:2221 与默认账号）。 */
    private FtpChannel openConfigured() throws java.io.IOException {
        return LinkFtp.openFirst(ctx, null, 0, DATA_TIMEOUT_MS, OPEN_TIMEOUT_MS);
    }

    /* ================================================================== */
    /* 对外接口（@JavascriptInterface，全部返回 JSON 字符串）               */
    /* ================================================================== */

    /** 连通性自检：只建立控制连接后立即断开，不读写任何文件 */
    @JavascriptInterface
    public String ping() {
        long t0 = System.currentTimeMillis();
        FtpChannel ftp = null;
        try {
            /* beta38：救援通道同样走配置的 host/port/账号/密码/PASV（LinkedFtp 回退矩阵） */
            ftp = openConfigured();
            JSONObject o = base("ping", true);
            o.put("summary", "FTP 通道可用");
            o.put("risk", "none");
            o.put("localIp", String.valueOf(ftp.localIp()));
            addLine(o, "通道：ftp://" + SrChejiDeployer.cfgHost(ctx) + ":"
                    + SrChejiDeployer.cfgFtpPort(ctx) + " 已登录（本机侧 IP " + ftp.localIp() + "）");
            addLine(o, "耗时：" + (System.currentTimeMillis() - t0) + " ms");
            addLine(o, "说明：FTP 只能读和覆盖，不能删除、不能改权限，因此本模块全部采用「覆盖为空壳」方案");
            return o.toString();
        } catch (Exception e) {
            return fail("ping", "FTP 通道不可用：" + msgOf(e));
        } finally {
            quietClose(ftp);
        }
    }

    /**
     * 只读诊断：把仪表上所有可能造成黑屏的自启入口、以及开机脚本的完整性全部查一遍。
     *
     * <p>本方法<b>不写任何文件</b>，可反复执行。前端应把它作为急救第一步。</p>
     */
    @JavascriptInterface
    public String diagnose() {
        if (!BUSY.compareAndSet(false, true)) {
            return busy("diagnose");
        }
        FtpChannel ftp = null;
        try {
            ftp = openConfigured();

            JSONObject o = base("diagnose", true);
            List<String> findings = new ArrayList<>();
            int highCount = 0;
            int warnCount = 0;

            /* ---------- 1. v2.2.7 自愈入口（首要元凶） ---------- */
            FileState probe = stat(ftp, R_PROBE_SRBOOT, true);
            addLine(o, "[1] " + R_PROBE_SRBOOT);
            if (!probe.exists) {
                addLine(o, "    不存在 —— 该自愈入口已清干净");
            } else if (probe.noop) {
                addLine(o, "    存在（" + probe.size + " 字节）—— 已是空壳 exit 0，链路已废，无风险");
            } else {
                addLine(o, "    存在（" + probe.size + " 字节）—— 内容仍是有效脚本，30510 每 60s 会执行它");
                addLine(o, "    特征：" + probe.feature);
                findings.add("高危：v2.2.7 自愈入口 " + R_PROBE_SRBOOT + " 仍在生效，30510 每 60s 执行一次");
                highCount++;
            }

            /* ---------- 2. 新版 SR 入口（默认不动，仅报告） ---------- */
            FileState srBoot = stat(ftp, R_SR_SRBOOT, true);
            addLine(o, "[2] " + R_SR_SRBOOT);
            if (!srBoot.exists) {
                addLine(o, "    不存在 —— 新版 SR 未部署");
            } else {
                addLine(o, "    存在（" + srBoot.size + " 字节）" + (srBoot.noop ? " —— 空壳 exit 0" : " —— 有效脚本（新版 SR 正常运行入口）"));
                if (srBoot.noop) {
                    addLine(o, "    提示：SR 已被停用，若你正在用新版 SR，这是「已关闭」状态而非故障");
                }
            }

            /* ---------- 3. srwatch + srfwd 组合风险 ---------- */
            FileState srWatch = stat(ftp, R_SR_WATCH, true);
            FileState srFwd = stat(ftp, R_SR_FWD, false);
            addLine(o, "[3] " + R_SR_WATCH + " / " + R_SR_FWD);
            if (!srWatch.exists) {
                addLine(o, "    srwatch.sh 不存在 —— 未启用 stream 模式看门狗");
            } else if (!srWatch.noop && !srFwd.exists) {
                addLine(o, "    srwatch.sh 存在且 srfwd 缺失 —— stream 模式将用 ps|grep 判活");
                addLine(o, "    风险：ps 不吐完整 cmdline，判活恒失败 → 每 30s 拉起一个新进程");
                findings.add("中危：srwatch.sh 存在但 srfwd 缺失，看门狗会每 30s 重复拉起进程");
                warnCount++;
            } else if (!srWatch.noop && srFwd.exists) {
                addLine(o, "    srwatch.sh 与 srfwd 均在 —— 判活正常，无重复拉起风险");
            } else {
                addLine(o, "    srwatch.sh 已空壳 —— 看门狗已停用");
            }

            /* ---------- 4. 开机脚本完整性（致命项） ---------- */
            addLine(o, "[4] 开机脚本完整性（只读，本模块永不写入）");
            checkBootScript(ftp, o, findings, R_P7BOOT, true);
            checkBootScript(ftp, o, findings, R_RCLOCAL, false);

            /* ---------- 5. 版本探测（尽力而为，失败不影响修复） ---------- */
            addLine(o, "[5] 仪表侧版本探测（尽力而为）");
            String ver = probeVersion(ftp);
            addLine(o, "    " + (ver == null ? "未探测到版本标记（不影响修复；自愈入口是否存在才是判据）" : ver));

            /* ---------- 6. 本地还原点 ---------- */
            List<Backup> bks = listBackups();
            addLine(o, "[6] 本地还原点：" + bks.size() + " 个（存于 App 私有目录，卸载 App 会一并清除）");
            for (int i = 0; i < bks.size() && i < 6; i++) {
                Backup b = bks.get(i);
                addLine(o, "    " + b.fmtTime + "  " + b.slug);
            }

            /* ---------- 结论 ---------- */
            String risk = highCount > 0 ? "high" : (warnCount > 0 ? "warn" : "none");
            o.put("risk", risk);
            if (highCount > 0) {
                o.put("summary", "发现 " + highCount + " 处高危自启入口，建议执行「停用自愈」");
                addLine(o, "");
                addLine(o, "结论：高危 " + highCount + " 项、提示 " + warnCount + " 项 —— 可执行「停用自愈」(仅清 v2.2.7 残留)");
            } else if (warnCount > 0) {
                o.put("summary", "无高危入口，有 " + warnCount + " 处提示项");
                addLine(o, "");
                addLine(o, "结论：高危 0 项、提示 " + warnCount + " 项 —— 无需停用自愈，按提示项单独处理");
            } else {
                o.put("summary", "未发现自启残留，链路干净");
                addLine(o, "");
                addLine(o, "结论：未发现会造成黑屏的自启残留，无需动作");
            }

            JSONArray fa = new JSONArray();
            for (String s : findings) {
                fa.put(s);
            }
            o.put("findings", fa);
            return o.toString();

        } catch (Exception e) {
            Log.w(TAG, "diagnose failed", e);
            return fail("diagnose", "诊断失败：" + msgOf(e));
        } finally {
            quietClose(ftp);
            BUSY.set(false);
        }
    }

    /**
     * 停用自愈：先留档、再把自启入口覆盖为空壳 exit 0。
     *
     * @param mode "legacy" = 只清 v2.2.7 的 {@code p7assist/probe/srboot.sh}（默认、安全）；
     *             "all"    = 连同新版 {@code sr/srboot.sh} 与 {@code sr/srwatch.sh} 一起停（会停掉新 SR）
     */
    @JavascriptInterface
    public String disarm(String mode) {
        if (!BUSY.compareAndSet(false, true)) {
            return busy("disarm");
        }
        final boolean all = "all".equalsIgnoreCase(trim(mode));
        List<String> targets = new ArrayList<>();
        targets.add(R_PROBE_SRBOOT);
        if (all) {
            targets.add(R_SR_SRBOOT);
            targets.add(R_SR_WATCH);
        }

        FtpChannel ftp = null;
        try {
            ftp = openConfigured();

            JSONObject o = base("disarm", true);
            addLine(o, "模式：" + (all ? "停用全部链路（含新版 SR，新 SR 将不可用）" : "仅停用 v2.2.7 自愈残留（新版 SR 不受影响）"));
            addLine(o, "");

            int done = 0;
            int skip = 0;
            int err = 0;

            for (String path : targets) {
                /* 白名单硬校验：即便上层传错，也写不到 p7boot.sh */
                if (!isWriteAllowed(path)) {
                    addLine(o, "拒绝写入 " + path + "（不在白名单，属开机关键脚本）");
                    err++;
                    continue;
                }

                addLine(o, "▶ " + path);
                long size = ftp.size(path);
                if (size < 0) {
                    addLine(o, "    不存在，跳过");
                    skip++;
                    continue;
                }

                byte[] raw;
                try {
                    raw = ftp.retr(path);
                } catch (Exception e) {
                    addLine(o, "    读取失败：" + msgOf(e) + " —— 未做任何改动");
                    err++;
                    continue;
                }

                if (isNoop(raw)) {
                    addLine(o, "    已是空壳 exit 0，跳过");
                    skip++;
                    continue;
                }

                /* 先读后写：备份失败必须中止，绝不出现"没备成就覆盖" */
                Backup bk;
                try {
                    bk = saveBackup(path, raw);
                } catch (Exception e) {
                    addLine(o, "    留档失败：" + msgOf(e) + " —— 已中止，原文件未改动");
                    err++;
                    continue;
                }
                addLine(o, "    已留档：" + bk.file.getName() + "（" + raw.length + " 字节，md5 " + FtpChannel.md5Hex(raw) + "）");

                /* 覆盖写：同路径 STOR，保留 inode / 权限 / SELinux 标签 */
                try {
                    ftp.stor(path, NOOP_BYTES);
                } catch (Exception e) {
                    addLine(o, "    覆盖失败：" + msgOf(e) + " —— 还原点已存在，可稍后重试");
                    err++;
                    continue;
                }

                /* 回读校验：确认真的变成空壳了 */
                boolean okVerify;
                String vMsg;
                try {
                    byte[] back = ftp.retr(path);
                    okVerify = isNoop(back);
                    vMsg = "回读 " + (back == null ? 0 : back.length) + " 字节，md5 " + FtpChannel.md5Hex(back);
                } catch (Exception e) {
                    okVerify = false;
                    vMsg = "回读失败：" + msgOf(e);
                }

                if (okVerify) {
                    addLine(o, "    已覆盖为空壳 exit 0，" + vMsg + " ✔");
                    addLine(o, "    权限与 inode 未变（STOR 覆盖不重建文件），自启行照旧指向它，执行即退出");
                    done++;
                } else {
                    addLine(o, "    已写入但校验未通过：" + vMsg + " ✘");
                    addLine(o, "    说明：服务端可能未落盘，建议重新诊断；如仍异常可用「回滚」还原");
                    err++;
                }
            }

            addLine(o, "");
            if (done > 0) {
                addLine(o, "结果：成功停用 " + done + " 项，跳过 " + skip + " 项，失败 " + err + " 项");
                addLine(o, "");
                addLine(o, "下一步：重启仪表（长按音量键 / 断电重启）才能真正清掉已堆积的取数进程。");
                addLine(o, "重启后自启行仍会执行被空壳化的脚本，但一执行就 exit 0，不会再拉起任何进程。");
                addLine(o, "确认黑屏已解除后，可重新执行「SR 部署」恢复链路——部署流程会写回正常脚本。");
                o.put("summary", "已停用 " + done + " 项自愈入口");
                o.put("ok", err == 0);
            } else if (err > 0) {
                addLine(o, "结果：未完成任何停用（成功 0，跳过 " + skip + "，失败 " + err + "）");
                o.put("summary", "停用未完成，详见日志");
                o.put("ok", false);
            } else {
                addLine(o, "结果：目标已是空壳或不存在，无需动作");
                o.put("summary", "无需动作");
            }
            o.put("risk", err > 0 ? "warn" : "none");
            return o.toString();

        } catch (Exception e) {
            Log.w(TAG, "disarm failed", e);
            return fail("disarm", "停用失败：" + msgOf(e));
        } finally {
            quietClose(ftp);
            BUSY.set(false);
        }
    }

    /** 回滚：从 App 私有目录的还原点把最近一次被改动过的文件原样写回 */
    @JavascriptInterface
    public String rollback() {
        if (!BUSY.compareAndSet(false, true)) {
            return busy("rollback");
        }
        List<Backup> bks = listBackups();
        FtpChannel ftp = null;
        try {
            JSONObject o = base("rollback", true);
            if (bks.isEmpty()) {
                addLine(o, "本机没有任何还原点，无法回滚");
                addLine(o, "说明：还原点只存在于做过「停用自愈」的那台手机上；卸载 App 会一并清除");
                o.put("summary", "无还原点");
                o.put("risk", "none");
                return o.toString();
            }

            ftp = openConfigured();

            /* 每个目标取最新一个还原点（还原点按时间倒序） */
            List<String> seen = new ArrayList<>();
            int done = 0;
            int err = 0;
            for (Backup bk : bks) {
                if (seen.contains(bk.path)) {
                    continue;
                }
                seen.add(bk.path);
                addLine(o, "▶ " + bk.path);
                addLine(o, "    使用还原点：" + bk.file.getName() + "（" + bk.fmtTime + "）");

                if (!isWriteAllowed(bk.path)) {
                    addLine(o, "    拒绝写入：该路径不在白名单");
                    err++;
                    continue;
                }

                byte[] raw;
                try {
                    raw = readFile(bk.file);
                } catch (Exception e) {
                    addLine(o, "    读取还原点失败：" + msgOf(e));
                    err++;
                    continue;
                }

                try {
                    ftp.stor(bk.path, raw);
                } catch (Exception e) {
                    addLine(o, "    写回失败：" + msgOf(e));
                    err++;
                    continue;
                }

                String expect = FtpChannel.md5Hex(raw);
                String actual = "";
                try {
                    actual = FtpChannel.md5Hex(ftp.retr(bk.path));
                } catch (Exception e) {
                    addLine(o, "    写回后回读失败：" + msgOf(e));
                }
                if (expect.equals(actual)) {
                    addLine(o, "    已还原（" + raw.length + " 字节，md5 " + actual + "）✔");
                    done++;
                } else {
                    addLine(o, "    已写入但 md5 不一致（期望 " + expect + "，实际 " + actual + "）✘");
                    err++;
                }
            }

            addLine(o, "");
            if (done > 0) {
                addLine(o, "结果：已还原 " + done + " 项，失败 " + err + " 项");
                addLine(o, "提示：还原后请重新执行「链路自检」确认 SR 是否正常；改动会在仪表下次执行脚本时生效。");
                o.put("summary", "已还原 " + done + " 项");
                o.put("ok", err == 0);
            } else {
                addLine(o, "结果：还原未完成（失败 " + err + " 项）");
                o.put("summary", "还原未完成");
                o.put("ok", false);
            }
            o.put("risk", err > 0 ? "warn" : "none");
            return o.toString();

        } catch (Exception e) {
            Log.w(TAG, "rollback failed", e);
            return fail("rollback", "回滚失败：" + msgOf(e));
        } finally {
            quietClose(ftp);
            BUSY.set(false);
        }
    }

    /** 列出本机还原点（只读本地文件，不连仪表） */
    @JavascriptInterface
    public String backups() {
        try {
            JSONObject o = base("backups", true);
            List<Backup> bks = listBackups();
            addLine(o, "本机还原点：" + bks.size() + " 个");
            addLine(o, "目录：" + backupDir().getAbsolutePath());
            addLine(o, "");
            for (Backup b : bks) {
                addLine(o, b.fmtTime + "  " + b.path + "  (" + b.file.length() + " 字节)");
            }
            if (bks.isEmpty()) {
                addLine(o, "（暂无。执行「停用自愈」时会自动留档，每个文件一份）");
            }
            o.put("summary", bks.size() + " 个还原点");
            o.put("risk", "none");
            return o.toString();
        } catch (Exception e) {
            return fail("backups", "读取还原点失败：" + msgOf(e));
        }
    }

    /* ================================================================== */
    /* 诊断辅助                                                            */
    /* ================================================================== */

    /** 单个远端文件的状态快照 */
    private static final class FileState {
        boolean exists;
        long size;
        /** 内容是否为 exit 0 空壳 */
        boolean noop;
        /** 有效脚本时的特征摘要 */
        String feature = "";
    }

    /**
     * 查远端文件状态。
     *
     * @param readContent 是否读取内容判断是否空壳（二进制文件传 false，只查大小）
     */
    private FileState stat(FtpChannel ftp, String path, boolean readContent) {
        FileState st = new FileState();
        try {
            long sz = -1;
            try {
                sz = ftp.size(path);
            } catch (Exception ignore) {
                /* 部分服务端对不存在的文件直接抛异常而不是返回 -1，统一走下方兜底判定 */
            }

            if (sz < 0) {
                /* SIZE 返回 -1 / 不可用时的兜底：用 LIST 确认文件是否真的存在，
                   避免把"服务端不支持 SIZE"误判成"文件不存在" */
                if (!listExists(ftp, path)) {
                    st.exists = false;
                    return st;
                }
                st.exists = true;
                if (!readContent) {
                    return st;
                }
                byte[] raw = ftp.retr(path);
                st.size = raw == null ? 0 : raw.length;
                st.noop = isNoop(raw);
                if (!st.noop) {
                    st.feature = describe(raw);
                }
                return st;
            }

            st.exists = true;
            st.size = sz;
            if (!readContent || sz > MAX_TEXT_READ) {
                return st;
            }
            byte[] raw = ftp.retr(path);
            st.noop = isNoop(raw);
            if (!st.noop) {
                st.feature = describe(raw);
            }
        } catch (Exception e) {
            st.exists = false;
            st.feature = "查询异常：" + msgOf(e);
        }
        return st;
    }

    /**
     * 用 LIST 判断远端文件是否存在（SIZE 不可用时的兜底）。
     * FTP 根为 /data，path 形如 {@code p7assist/probe/srboot.sh} 或 {@code p7boot.sh}。
     */
    private boolean listExists(FtpChannel ftp, String path) {
        try {
            int slash = path.lastIndexOf('/');
            String dir = slash < 0 ? "" : path.substring(0, slash);
            String name = slash < 0 ? path : path.substring(slash + 1);
            List<String> rows = ftp.list(dir);
            if (rows == null) {
                return false;
            }
            for (String row : rows) {
                String t = row.trim();
                if (t.length() == 0) {
                    continue;
                }
                /* LIST 行格式：-rwxr-xr-x 1 user group 1234 Nov 21 10:00 name */
                String[] p = t.split("\\s+");
                String fn = p.length > 0 ? p[p.length - 1] : "";
                if (fn.equals(name)) {
                    return true;
                }
                /* 极少数服务端 LIST 只回裸文件名 */
                if (p.length == 1 && t.equals(name)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 检查开机脚本：权限位 + if/fi 配平 + SR 自启行位置。
     *
     * <p>这三项任一异常都会让仪表<b>彻底起不来</b>，所以只报告、不修改——
     * FTP 改不了权限，强行覆盖只会把 644 写得更实。</p>
     */
    private void checkBootScript(FtpChannel ftp, JSONObject o, List<String> findings,
                                 String path, boolean checkSfBlock) {
        try {
            long sz = ftp.size(path);
            if (sz < 0) {
                addLine(o, "    " + path + "：不存在（" + (checkSfBlock ? "异常，开机脚本缺失" : "无此文件，正常") + "）");
                if (checkSfBlock) {
                    findings.add("异常：开机脚本 " + path + " 不存在");
                }
                return;
            }

            String perm = permOf(ftp, path);
            byte[] raw = sz <= MAX_TEXT_READ ? ftp.retr(path) : null;
            String text = raw == null ? "" : new String(raw, StandardCharsets.UTF_8);

            StringBuilder sb = new StringBuilder();
            sb.append("    ").append(path).append("：").append(sz).append(" 字节");
            if (perm != null) {
                sb.append("，权限 ").append(perm);
            }
            addLine(o, sb.toString());

            /* 权限位：644 且被 boot 直接执行 = 致命 */
            if (perm != null && !perm.contains("x")) {
                addLine(o, "      ⚠ 无可执行位（" + perm + "）：若由 boot 直接执行，下次开机将无法启动");
                addLine(o, "        本模块不会写它（FTP 写回只会固化成 644，不能修）");
                addLine(o, "        需在 30510 可用时用 chmod 755 修复");
                findings.add("致命：开机脚本 " + path + " 无可执行位（" + perm + "），开机链可能断裂");
            }

            if (text.isEmpty()) {
                return;
            }

            /* if/fi 配平：cut-autoboot 曾把外层 fi 一并删掉导致语法断裂 */
            if (checkSfBlock) {
                int ifCnt = countWord(text, "if ");
                int fiCnt = countWord(text, "fi");
                addLine(o, "      if 出现 " + ifCnt + " 次 / fi 出现 " + fiCnt + " 次"
                        + (ifCnt == fiCnt ? "（配平）" : "（⚠ 不配平，语法可能已断裂）"));
                if (ifCnt != fiCnt) {
                    findings.add("致命：开机脚本 " + path + " 的 if/fi 不配平（if " + ifCnt + " / fi " + fiCnt
                            + "），可能语法断裂导致开机失败");
                }
            }

            /* SR 自启行 */
            List<String> srLines = new ArrayList<>();
            String[] lines = text.split("\r?\n");
            for (int i = 0; i < lines.length; i++) {
                String ln = lines[i].trim();
                if (ln.startsWith("#")) {
                    continue;
                }
                if (ln.contains("srboot.sh") || ln.contains("srwatch.sh") || ln.contains("srstream.sh")) {
                    srLines.add((i + 1) + ": " + ln);
                }
            }
            if (srLines.isEmpty()) {
                addLine(o, "      未发现 SR 自启行");
            } else {
                addLine(o, "      发现 " + srLines.size() + " 条 SR 自启行：");
                for (String s : srLines) {
                    addLine(o, "        " + s);
                }
                addLine(o, "      说明：这些行指向的脚本被本模块覆盖为空壳后，执行即退出，不会拉起进程；");
                addLine(o, "            行本身保留不动，开机链结构不受影响");
            }

        } catch (Exception e) {
            addLine(o, "    " + path + "：检查异常 " + msgOf(e));
        }
    }

    /** 从根目录 LIST 结果解析权限位；拿不到返回 null */
    private String permOf(FtpChannel ftp, String name) {
        try {
            List<String> rows = ftp.list("");
            for (String row : rows) {
                String[] p = row.trim().split("\\s+");
                if (p.length < 9) {
                    continue;
                }
                String fn = p[p.length - 1];
                if (fn.equals(name) || fn.endsWith("/" + name)) {
                    String perm = p[0];
                    if (perm.length() >= 10 && (perm.charAt(0) == '-' || perm.charAt(0) == 'd')) {
                        return perm.substring(1);
                    }
                }
            }
        } catch (Exception ignored) {
            /* 权限非必需信息，取不到不影响诊断 */
        }
        return null;
    }

    /** 尽力探测仪表侧版本标记（读 p7setup.sh 头部注释），失败返回 null */
    private String probeVersion(FtpChannel ftp) {
        try {
            long sz = ftp.size(R_P7SETUP);
            if (sz <= 0 || sz > MAX_TEXT_READ) {
                return null;
            }
            String head = new String(ftp.retr(R_P7SETUP), StandardCharsets.UTF_8);
            String[] lines = head.split("\r?\n");
            int n = 0;
            for (String ln : lines) {
                String t = ln.trim();
                if (t.contains("v2.2.7") || t.contains("v2.2.") || t.contains("VERSION") || t.contains("VER=")) {
                    return "检测到标记：" + t;
                }
                if (++n > 30) {
                    break;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /* ================================================================== */
    /* 内容判定                                                            */
    /* ================================================================== */

    /**
     * 判断脚本内容是否为"空壳"：去掉 shebang 与注释后，只剩 exit 0（或无有效语句）。
     */
    private static boolean isNoop(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return false;
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        int meaningful = 0;
        boolean hasExit0 = false;
        for (String line : text.split("\r?\n")) {
            String t = line.trim();
            if (t.length() == 0 || t.startsWith("#")) {
                continue;
            }
            meaningful++;
            if (t.equals("exit 0") || t.equals("exit 0;") || t.equals(":")) {
                hasExit0 = true;
                continue;
            }
            /* 出现任何其它语句就说明不是空壳 */
            return false;
        }
        return hasExit0 || meaningful == 0;
    }

    /** 概括有效脚本的特征，供诊断输出用 */
    private static String describe(byte[] raw) {
        if (raw == null) {
            return "无法读取";
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        List<String> hits = new ArrayList<>();
        if (text.contains("while")) hits.add("while 循环");
        if (text.contains("sleep")) hits.add("sleep 等待");
        if (text.contains("srfwd")) hits.add("srfwd");
        if (text.contains("srstream")) hits.add("srstream");
        if (text.contains("p7assistctl")) hits.add("p7assistctl");
        if (text.contains("30510")) hits.add("30510");
        if (text.contains("srwatch")) hits.add("srwatch");
        if (hits.isEmpty()) {
            return raw.length + " 字节脚本";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            if (i > 0) sb.append(" / ");
            sb.append(hits.get(i));
        }
        return sb.toString();
    }

    private static int countWord(String text, String word) {
        int c = 0;
        int i = 0;
        while (true) {
            int p = text.indexOf(word, i);
            if (p < 0) {
                break;
            }
            /* if 后面必须跟空格或括号，避免匹配到 elif / notify 等 */
            if (word.equals("if ")) {
                boolean prevOk = p == 0 || !Character.isLetterOrDigit(text.charAt(p - 1));
                if (!prevOk) {
                    i = p + word.length();
                    continue;
                }
            }
            /* fi 必须是独立单词，避免匹配到 config 里的 fi */
            if (word.equals("fi")) {
                boolean prevOk = p == 0 || !Character.isLetterOrDigit(text.charAt(p - 1)) && text.charAt(p - 1) != '_';
                boolean nextOk = p + 2 >= text.length()
                        || (!Character.isLetterOrDigit(text.charAt(p + 2)) && text.charAt(p + 2) != '_');
                if (!prevOk || !nextOk) {
                    i = p + 2;
                    continue;
                }
            }
            c++;
            i = p + word.length();
        }
        return c;
    }

    /* ================================================================== */
    /* 留档与回滚                                                          */
    /* ================================================================== */

    private static final class Backup {
        String path;
        File file;
        String fmtTime;
        String slug;
    }

    private File backupDir() {
        File d = new File(ctx.getFilesDir(), BACKUP_DIR);
        if (!d.exists()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    /** 路径转文件名安全 slug：p7assist/probe/srboot.sh → p7assist__probe__srboot.sh */
    private static String slugOf(String path) {
        return path.replace('/', '_').replace('\\', '_');
    }

    /** 先读后写第一步：把原内容落到 App 私有目录 */
    private Backup saveBackup(String path, byte[] raw) throws Exception {
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        String slug = slugOf(path);
        File f = new File(backupDir(), slug + "." + ts + ".bak");
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(raw);
            fos.flush();
        } finally {
            try { fos.close(); } catch (Exception ignored) { }
        }
        if (!f.exists() || f.length() != raw.length) {
            throw new Exception("备份落盘不完整（期望 " + raw.length + "，实际 " + f.length() + "）");
        }
        Backup b = new Backup();
        b.path = path;
        b.file = f;
        b.fmtTime = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                .format(new Date(f.lastModified()));
        b.slug = slug;
        return b;
    }

    /** 列出全部还原点，按时间倒序 */
    private List<Backup> listBackups() {
        List<Backup> out = new ArrayList<>();
        File d = new File(ctx.getFilesDir(), BACKUP_DIR);
        if (!d.exists()) {
            return out;
        }
        File[] fs = d.listFiles();
        if (fs == null) {
            return out;
        }
        for (File f : fs) {
            String n = f.getName();
            if (!f.isFile() || !n.endsWith(".bak")) {
                continue;
            }
            /* <slug>.<yyyyMMdd_HHmmss>.bak */
            int dot = n.lastIndexOf('.');
            int prevDot = n.lastIndexOf('.', dot - 1);
            if (prevDot <= 0) {
                continue;
            }
            String slug = n.substring(0, prevDot);
            Backup b = new Backup();
            b.file = f;
            b.slug = slug;
            b.path = restorePathOf(slug);
            b.fmtTime = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                    .format(new Date(f.lastModified()));
            out.add(b);
        }
        java.util.Collections.sort(out, new java.util.Comparator<Backup>() {
            @Override
            public int compare(Backup a, Backup b) {
                long ta = a.file.lastModified();
                long tb = b.file.lastModified();
                if (ta == tb) return 0;
                return ta > tb ? -1 : 1;
            }
        });
        return out;
    }

    /** slug 还原为远端路径；未知 slug 返回空串（随后会被白名单拒绝） */
    private static String restorePathOf(String slug) {
        for (String p : WRITE_ALLOW) {
            if (slugOf(p).equals(slug)) {
                return p;
            }
        }
        return "";
    }

    private static byte[] readFile(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        FileInputStream fis = new FileInputStream(f);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
        } finally {
            try { fis.close(); } catch (Exception ignored) { }
        }
        return bos.toByteArray();
    }

    /* ================================================================== */
    /* 安全与输出                                                          */
    /* ================================================================== */

    /** 写入白名单硬校验：p7boot.sh / rc.local / p7setup.sh 永远返回 false */
    private static boolean isWriteAllowed(String path) {
        if (path == null) {
            return false;
        }
        String p = path.trim();
        for (String a : WRITE_ALLOW) {
            if (a.equals(p)) {
                return true;
            }
        }
        return false;
    }

    private static JSONObject base(String action, boolean ok) {
        JSONObject o = new JSONObject();
        try {
            o.put("action", action);
            o.put("ok", ok);
            o.put("accepted", true);
            o.put("busy", false);
            o.put("lines", new JSONArray());
            o.put("host", FTP_HOST + ":" + FTP_PORT);
        } catch (Exception ignored) {
            /* JSON 拼装异常不阻断主流程 */
        }
        return o;
    }

    /** 往 JSON 的 lines 数组追加一行日志 */
    private static void addLine(JSONObject o, String line) {
        try {
            JSONArray a = o.optJSONArray("lines");
            if (a == null) {
                a = new JSONArray();
                o.put("lines", a);
            }
            a.put(line);
        } catch (Exception ignored) {
            /* 日志追加失败不影响结果 */
        }
    }

    private static String fail(String action, String msg) {
        JSONObject o = base(action, false);
        try {
            o.put("summary", msg);
            o.put("risk", "none");
            addLine(o, msg);
        } catch (Exception ignored) {
            /* 兜底 */
        }
        return o.toString();
    }

    private static String busy(String action) {
        JSONObject o = base(action, false);
        try {
            o.put("busy", true);
            o.put("accepted", false);
            o.put("summary", "上一个急救动作还在执行，请稍候");
            addLine(o, "上一个急救动作还在执行，请等它结束再操作（不要连点）");
        } catch (Exception ignored) {
            /* 兜底 */
        }
        return o.toString();
    }

    private static void quietClose(FtpChannel ftp) {
        if (ftp != null) {
            try {
                ftp.close();
            } catch (Exception ignored) {
                /* 关闭异常无处理价值 */
            }
        }
    }

    private static String msgOf(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        String m = e.getMessage();
        return (m == null || m.trim().length() == 0) ? e.getClass().getSimpleName() : m;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
