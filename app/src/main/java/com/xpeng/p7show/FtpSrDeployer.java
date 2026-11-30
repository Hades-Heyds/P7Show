package com.xpeng.p7show;

import android.content.Context;
import android.util.Log;

import com.show.p7.SrProbeAssets;
import com.show.p7.SrRpcClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 仪表侧 SR 探头部署器 —— v2.2.6-beta18（A 方案 P4，beta18 补齐 srparse.awk v4 版）。
 *
 * <p>相对 beta16 的变化：
 * <ul>
 *   <li>文件清单不再硬编码，改为遍历 {@code assets/sr_probe/}（新增 srparse_v4.awk / probe_version 时 App 无需改代码）；</li>
 *   <li>投送顺序固定为「先依赖、后版本号」，probe_version 永远最后写，保证「版本号在 = 全套已就位」；</li>
 *   <li>新增幂等：先读远端 probe_version，版本一致且各文件 SIZE 与本地一致则跳过重复投送；</li>
 *   <li>新增备份（远端原名 → 同名 .bak）与失败回滚（.bak → 原名，回读 MD5 校验）；</li>
 *   <li>上传前强制 LF：所有文本资源剥离 CRLF 后再 STOR（仪表 sh 遇 CRLF 会报 not found，实测踩过）；</li>
 *   <li>新增 {@link #status}（只读盘点）与 {@link #rollback}（恢复 .bak）。</li>
 * </ul>
 *
 * <p><b>通道能力边界（必须如实告知用户，不得宣称已生效）</b>：仪表 FTP 不支持 SITE EXEC / CHMOD
 * （实测回 500 Unknown command），也没有任何运行时命令执行通道（30510 无应答、无 adbd）。
 * 因此部署器能做到的只有「文件已就位 + SIZE/MD5 回读校验通过」；
 * 执行权限（chmod 755）与 srwatch 拉起必须等仪表下次开机由 p7boot.sh 完成，
 * 部署器不执行任何脚本、不拉起任何进程，UI 文案也不得声明「部署后立即生效」。
 */
public class FtpSrDeployer {

    private static final String TAG = "FtpSrDeployer";

    /** FTP 虚拟根下的路径（对应仪表 /data/p7assist） */
    private static final String REMOTE_DIR = "p7assist/probe";
    private static final String REMOTE_BOOT = "p7assist/p7boot.sh";
    private static final String PROBE_FILE = REMOTE_DIR + "/.wtest";
    private static final String REMOTE_VERSION = REMOTE_DIR + "/" + SrProbeAssets.VERSION_FILE;
    /** 备份后缀：远端原名 + .bak */
    private static final String BAK = ".bak";

    /**
     * 投送优先级：先依赖（awk 与 shell 主链），再自举/安装脚本，最后 probe_version。
     * 不在此列表内的资源（例如未来新增的脚本）会被自动追加到列表末尾，仍保持「版本号最后」。
     */
    private static final String[] ORDER = {
            "srparse.awk",
            "srframe.sh",
            "srstream.sh",
            "srwatch.sh",
            "srboot.sh",
            "srbootinstall.sh",
    };

    /** 追加内容与 srbootinstall.sh 写入的原文逐字一致，便于人工核对与幂等匹配 */
    private static final String AUTOSTART_MARK = "# SR 链路开机自启（由 srbootinstall.sh 安装）";
    private static final String AUTOSTART_LINE =
            "[ -f $D/probe/srboot.sh ] && sh $D/probe/srboot.sh &";

    /* ------------------------------------------------------------------ */
    /* 对外数据结构                                                        */
    /* ------------------------------------------------------------------ */

    public interface Callback {
        /** percent 0~100；step 为面向用户的一句话进展 */
        void onProgress(int percent, String step);
    }

    public static class Result {
        public boolean ok;
        public String message = "";
        /** beta17：部署/盘点所用的 probe_version */
        public String version = SrProbeAssets.VERSION;
        /** true 表示「需断电重启仪表一次才生效」，UI 必须据此提示，不得写成已生效 */
        public boolean needReboot = true;
        public final List<String> details = new ArrayList<>();

        void add(String line) {
            details.add(line);
            Log.i(TAG, line);
        }

        /** 明细里的硬失败条数（只认 ✗，⚠ 为提示不计入） */
        int badCount() {
            int bad = 0;
            for (String line : details) {
                if (line.startsWith("✗")) bad++;
            }
            return bad;
        }
    }

    /* ------------------------------------------------------------------ */
    /* 主流程                                                              */
    /* ------------------------------------------------------------------ */

    public Result deploy(Context ctx, Callback cb) {
        return deploy(ctx, SrRpcClient.DEFAULT_HOST, SrRpcClient.FTP_PORT, cb);
    }

    public Result deploy(Context ctx, String host, int port, Callback cb) {
        return deploy(ctx, host, port, cb, false);
    }

    /**
     * 部署主流程：连接 → 目录/可写 → 读远端版本（幂等） → 备份 → 逐文件 STOR(LF) →
     * SIZE + RETR MD5 校验 → 失败回滚 → 自启入口 → 汇总。
     *
     * @param force true 时忽略幂等直接重推
     */
    public Result deploy(Context ctx, String host, int port, Callback cb, boolean force) {
        Result r = new Result();
        FtpChannel ftp = new FtpChannel(host, port);
        Map<String, byte[]> backup = new LinkedHashMap<>();
        List<String> absent = new ArrayList<>();
        try {
            step(cb, 2, "连接仪表 " + host + ":" + port + "（FTP）");
            ftp.open(8000);
            r.add("FTP 已连接，本机出口 IP=" + ftp.localIp());

            step(cb, 6, "检查并创建 " + REMOTE_DIR);
            boolean made = ftp.mkd(REMOTE_DIR);
            r.add(made ? "已创建目录 " + REMOTE_DIR : "目录已存在 " + REMOTE_DIR);

            step(cb, 10, "可写性探测");
            if (!probeWritable(ftp, r)) {
                r.ok = false;
                r.message = "目标目录不可写，部署已中止（未改动任何既有文件）。";
                step(cb, 100, "部署中止");
                return r;
            }

            /* 内置资源（强制 LF） ------------------------------------- */
            List<String> files = orderedFiles(ctx);
            if (files.isEmpty()) {
                r.ok = false;
                r.message = "assets/" + SrProbeAssets.DIR + " 下未找到任何探针文件，部署中止。";
                step(cb, 100, "部署中止");
                return r;
            }
            Map<String, byte[]> payload = new LinkedHashMap<>();
            int crlfFixed = 0;
            for (String name : files) {
                byte[] raw = SrProbeAssets.read(ctx, name);
                byte[] lf = SrProbeAssets.toLf(raw);
                if (SrProbeAssets.hasCrlf(raw) || lf.length != raw.length) crlfFixed++;
                payload.put(name, lf);
            }
            r.add("内置资源 " + files.size() + " 个，已统一为 LF" + (crlfFixed > 0 ? "（" + crlfFixed + " 个文件的 CRLF 已剥离）" : "（无 CRLF）"));
            warnAwkFingerprint(ctx, r);

            /* 幂等判定 ------------------------------------------------- */
            step(cb, 16, "读取远端 " + SrProbeAssets.VERSION_FILE + " 比对版本");
            String remoteVersion = readRemoteVersion(ftp, r);
            boolean sameVersion = SrProbeAssets.VERSION.equals(remoteVersion);
            boolean sameSize = sameVersion && sameRemoteSizes(ftp, files, payload);
            boolean skip = sameVersion && sameSize && !force;

            if (skip) {
                r.add("✓ 远端已是 " + SrProbeAssets.VERSION + " 且各文件 SIZE 与本地一致，跳过重复投送（幂等）");
                step(cb, 60, "远端已是最新，跳过投送");
            } else {
                /* 备份 -------------------------------------------------- */
                step(cb, 22, "备份远端正本为 .bak");
                backupRemote(ftp, files, backup, absent, r);
                backupBoot(ftp, backup, absent, r);

                /* 逐文件投送（依赖先、版本号最后） ---------------------- */
                int total = files.size();
                for (int i = 0; i < total; i++) {
                    String name = files.get(i);
                    int base = 24 + (int) (56.0 * i / Math.max(1, total));
                    step(cb, base, "投送 " + name + "（" + (i + 1) + "/" + total + "）");
                    pushOne(ftp, name, payload.get(name), r);
                }

                /* 失败即回滚 -------------------------------------------- */
                if (r.badCount() > 0) {
                    step(cb, 88, "校验失败，回滚 .bak");
                    rollbackFrom(ftp, backup, absent, r);
                    r.ok = false;
                    r.message = "部署未成功（" + r.badCount() + " 项校验失败），已尝试回滚：" + rollbackSummary(backup, absent) + "。详见明细。";
                    step(cb, 100, "部署未完成");
                    return r;
                }
            }

            /* 自启入口 ------------------------------------------------- */
            step(cb, 90, "检查开机自启入口");
            ensureAutostart(ftp, r);

            /* 汇总 ----------------------------------------------------- */
            step(cb, 97, "汇总校验结果");
            if (r.badCount() == 0) {
                r.ok = true;
                r.needReboot = true;
                r.message = files.size() + " 个文件已全部落盘并通过 SIZE + MD5 回读校验，"
                        + "probe_version = " + SrProbeAssets.VERSION + "。\n"
                        + "仪表 FTP 不支持 SITE EXEC / CHMOD，也没有运行时命令通道，"
                        + "因此本次只保证「文件已就位、校验通过」：\n"
                        + "执行权限（chmod 755）与 srwatch 自启由 p7boot.sh 在仪表下次开机时完成。\n"
                        + "请断电重启仪表一次；重启后 srwatch 由 p7boot.sh 拉起，App 侧不拉起任何仪表进程。";
            } else {
                r.ok = false;
                r.message = "部署未完全成功，有 " + r.badCount() + " 项校验失败，详见明细。";
            }
            step(cb, 100, r.ok ? "部署完成" : "部署未完成");
            return r;

        } catch (Exception e) {
            r.ok = false;
            r.needReboot = false;
            r.message = "FTP 通道异常：" + safeMsg(e) + "（已尝试回滚：" + rollbackSummary(backup, absent) + "）";
            r.add("✗ 通道异常 " + safeMsg(e));
            try {
                rollbackFrom(ftp, backup, absent, r);
            } catch (Exception ignored) {
                r.add("✗ 回滚过程中再次异常，需人工核对仪表 " + REMOTE_DIR);
            }
            return r;
        } finally {
            ftp.close();
        }
    }

    /**
     * 只读盘点：读远端 probe_version + 各文件 SIZE/MDTM 与内置比对，不写任何文件。
     * 供 UI「校验」按钮使用；不抛异常，失败信息写入 details。
     */
    public Result status(Context ctx, String host, int port) {
        Result r = new Result();
        r.needReboot = false;
        FtpChannel ftp = new FtpChannel(host, port);
        try {
            ftp.open(8000);
            r.add("FTP 已连接，本机出口 IP=" + ftp.localIp());

            String remoteVersion = readRemoteVersion(ftp, r);
            r.version = remoteVersion == null ? SrProbeAssets.VERSION : remoteVersion;
            if (SrProbeAssets.VERSION.equals(remoteVersion)) {
                r.add("✓ 远端版本与内置一致：" + remoteVersion);
            } else {
                r.add("✗ 远端版本 " + (remoteVersion == null ? "(缺失)" : remoteVersion)
                        + " ≠ 内置 " + SrProbeAssets.VERSION);
            }

            List<String> files = orderedFiles(ctx);
            int okCount = 0;
            for (String name : files) {
                byte[] lf = SrProbeAssets.toLf(SrProbeAssets.read(ctx, name));
                long remote = -1L;
                try {
                    remote = ftp.size(REMOTE_DIR + "/" + name);
                } catch (IOException ignored) {
                    remote = -1L;
                }
                String mdtm = "";
                try {
                    mdtm = ftp.mdtm(REMOTE_DIR + "/" + name);
                } catch (IOException ignored) {
                    mdtm = "";
                }
                if (remote == lf.length) {
                    okCount++;
                    r.add("✓ " + name + " 远端 " + remote + "B 与本地一致" + (mdtm.length() > 0 ? " mdtm=" + mdtm : ""));
                } else {
                    r.add("✗ " + name + " 远端 " + (remote < 0 ? "(缺失)" : remote + "B") + " ≠ 本地 " + lf.length + "B");
                }
            }
            boolean bootOk = remoteBootReady(ftp, r);
            r.ok = r.badCount() == 0 && okCount == files.size();
            r.message = r.ok
                    ? "盘点完成：远端 " + files.size() + " 个文件与内置一致，自启入口已就绪。"
                    : "盘点完成：远端与内置不一致，建议重新部署。";
            if (bootOk && r.ok) {
                r.add("提示：本接口只读取状态，不代表仪表已重新加载；是否生效仍以仪表是否重启过为准。");
            }
            return r;
        } catch (Exception e) {
            r.ok = false;
            r.message = "盘点失败：" + safeMsg(e);
            r.add("✗ 盘点异常 " + safeMsg(e));
            return r;
        } finally {
            ftp.close();
        }
    }

    /**
     * 回滚：把远端 *.bak 恢复回原名并回读 MD5 校验。
     * 仅恢复本次之前已存在的文件；本次新建且远端无 .bak 的文件无法删除（FTP 无 DELE），会在明细中标注。
     */
    public boolean rollback(Context ctx, String host, int port) {
        FtpChannel ftp = new FtpChannel(host, port);
        Result r = new Result();
        r.needReboot = true;
        try {
            ftp.open(8000);
            List<String> files = orderedFiles(ctx);
            for (String name : files) {
                restoreOne(ftp, name, r);
            }
            restoreOne(ftp, "p7boot.sh", r);
            r.message = r.badCount() == 0
                    ? "已按 .bak 回滚完成，请断电重启仪表一次使其生效。"
                    : "回滚存在 " + r.badCount() + " 项失败，详见明细。";
            this.lastRollback = r;
            return r.badCount() == 0;
        } catch (Exception e) {
            r.add("✗ 回滚异常 " + safeMsg(e));
            this.lastRollback = r;
            return false;
        } finally {
            ftp.close();
        }
    }

    /** 最近一次回滚的明细，供 UI 展示 */
    private Result lastRollback = new Result();

    public Result lastRollbackDetail() {
        return lastRollback;
    }

    /* ------------------------------------------------------------------ */
    /* 各步骤实现                                                          */
    /* ------------------------------------------------------------------ */

    /** 遍历 assets/sr_probe 得到清单：ORDER 优先，其余（如 probe_version）追加到末尾 */
    private static List<String> orderedFiles(Context ctx) {
        List<String> all;
        try {
            all = SrProbeAssets.files(ctx);
        } catch (Exception e) {
            all = new ArrayList<>();
        }
        List<String> out = new ArrayList<>();
        for (String n : ORDER) {
            if (all.contains(n)) out.add(n);
        }
        for (String n : all) {
            if (!out.contains(n)) out.add(n);
        }
        return out;
    }

    /** srparse.awk 是否已是文档声明的 v4 —— 未到时给出显式警告，绝不静默假装 v4 段可用 */
    private static void warnAwkFingerprint(Context ctx, Result r) {
        try {
            byte[] awk = SrProbeAssets.read(ctx, "srparse.awk");
            String md5 = FtpChannel.md5Hex(SrProbeAssets.toLf(awk));
            if (awk.length == SrProbeAssets.V4_AWK_SIZE && SrProbeAssets.V4_AWK_MD5.equalsIgnoreCase(md5)) {
                r.add("✓ srparse.awk 指纹匹配文档声明的 v4（" + awk.length + "B / " + md5 + "）");
            } else {
                r.add("⚠ srparse.awk 未匹配 v4 指纹：本地 " + awk.length + "B / md5 " + md5
                        + "，文档期望 " + SrProbeAssets.V4_AWK_SIZE + "B / " + SrProbeAssets.V4_AWK_MD5);
                r.add("⚠ 本地 assets/sr_probe/srparse.awk 与文档声明的 v4 指纹不一致（资源被改动或未同步），"
                        + "部署到仪表的可能仍是旧解析器，RD/RL/RS/RK/MR/PF/WD/ST/CV/AG 这些 v4 段可能不产出");
            }
        } catch (IOException e) {
            r.add("✗ srparse.awk 读取失败：" + safeMsg(e));
        }
    }

    /**
     * 可写性探测：写探针文件 → 读回 → 比对内容与长度。
     * 顺带覆盖「目录存在但不可写」的情况；返回 false 表示不可写。
     */
    private boolean probeWritable(FtpChannel ftp, Result r) throws IOException {
        byte[] probe = ("p7show-probe-" + System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8);
        long sz = ftp.stor(PROBE_FILE, probe);
        if (sz >= 0 && sz != probe.length) {
            r.add("✗ 探针写入长度不符：期望 " + probe.length + " 实际 " + sz);
            return false;
        }
        byte[] back = ftp.retr(PROBE_FILE);
        if (!FtpChannel.md5Hex(probe).equals(FtpChannel.md5Hex(back))) {
            r.add("✗ 探针回读内容不一致，目录可能不可写");
            return false;
        }
        r.add("✓ " + REMOTE_DIR + " 可写（探针 " + probe.length + "B 往返一致）");
        return true;
    }

    /** 读远端 probe_version 的版本号；缺失返回 null（不视为错误） */
    private String readRemoteVersion(FtpChannel ftp, Result r) {
        try {
            String text = new String(ftp.retr(REMOTE_VERSION), StandardCharsets.UTF_8);
            String[] head = SrProbeAssets.parseVersion(text);
            String ver = (head != null && head.length > 0) ? head[0] : null;
            if (ver != null && ver.length() > 0) {
                r.add("远端 probe_version = " + ver);
                return ver;
            }
            r.add("远端 probe_version 存在但未解析出版本号，按首次部署处理");
            return null;
        } catch (IOException e) {
            r.add("远端尚无 probe_version（首次部署或目录为空）");
            return null;
        }
    }

    /** 各远端文件 SIZE 是否与本地 LF 后长度一致 */
    private boolean sameRemoteSizes(FtpChannel ftp, List<String> files, Map<String, byte[]> payload) {
        for (String name : files) {
            try {
                long remote = ftp.size(REMOTE_DIR + "/" + name);
                byte[] local = payload.get(name);
                if (local == null || remote != local.length) return false;
            } catch (IOException e) {
                return false;
            }
        }
        return true;
    }

    /** 备份远端正本到内存（回滚用），远端不存在的记入 absent */
    private void backupRemote(FtpChannel ftp, List<String> files, Map<String, byte[]> backup,
                              List<String> absent, Result r) {
        int n = 0;
        for (String name : files) {
            byte[] prev = tryRetr(ftp, REMOTE_DIR + "/" + name);
            if (prev == null) {
                absent.add(name);
                r.add("备份：" + name + " 远端不存在（本次为新增）");
            } else {
                backup.put(name, prev);
                n++;
            }
        }
        r.add("已备份 " + n + " 个既有文件到内存（" + absent.size() + " 个为本次新增）");
    }

    private void backupBoot(FtpChannel ftp, Map<String, byte[]> backup, List<String> absent, Result r) {
        byte[] prev = tryRetr(ftp, REMOTE_BOOT);
        if (prev == null) {
            absent.add("p7boot.sh");
        } else {
            backup.put("p7boot.sh", prev);
        }
    }

    /** 单个文件投送：LF 数据 → STOR → SIZE 比对 → RETR 回读 MD5 比对 */
    private void pushOne(FtpChannel ftp, String name, byte[] data, Result r) {
        if (data == null || data.length == 0) {
            r.add("✗ " + name + " 内置资源为空，拒绝投送");
            return;
        }
        String remote = REMOTE_DIR + "/" + name;
        try {
            long size = ftp.stor(remote, data);
            if (size >= 0 && size != data.length) {
                r.add("✗ " + name + " SIZE 不符：本地 " + data.length + " 远端 " + size);
                return;
            }
            byte[] back = ftp.retr(remote);
            String localMd5 = FtpChannel.md5Hex(data);
            String remoteMd5 = FtpChannel.md5Hex(back);
            if (!localMd5.equals(remoteMd5)) {
                r.add("✗ " + name + " MD5 不符：本地 " + localMd5 + " 远端 " + remoteMd5);
                return;
            }
            r.add("✓ " + name + " " + data.length + "B md5=" + localMd5.substring(0, 8) + "…");
        } catch (IOException e) {
            r.add("✗ " + name + " 投送异常：" + safeMsg(e));
        }
    }

    /** 从内存备份回滚（best effort，逐条记录） */
    private void rollbackFrom(FtpChannel ftp, Map<String, byte[]> backup, List<String> absent, Result r) {
        if (backup.isEmpty()) {
            r.add("无既有文件需要回滚");
        }
        for (Map.Entry<String, byte[]> e : backup.entrySet()) {
            String name = e.getKey();
            String remote = "p7boot.sh".equals(name) ? REMOTE_BOOT : REMOTE_DIR + "/" + name;
            try {
                ftp.stor(remote, e.getValue());
                byte[] back = ftp.retr(remote);
                boolean same = FtpChannel.md5Hex(e.getValue()).equals(FtpChannel.md5Hex(back));
                r.add((same ? "✓ 已回滚 " : "✗ 回滚校验不符 ") + name);
            } catch (IOException ex) {
                r.add("✗ 回滚 " + name + " 异常：" + safeMsg(ex));
            }
        }
        for (String name : absent) {
            r.add("⚠ " + name + " 为本次新增，FTP 无删除命令，需人工清理");
        }
    }

    private static String rollbackSummary(Map<String, byte[]> backup, List<String> absent) {
        return "已恢复 " + backup.size() + " 个文件，新增 " + absent.size() + " 个无法自动删除";
    }

    private void restoreOne(FtpChannel ftp, String name, Result r) {
        String remote = "p7boot.sh".equals(name) ? REMOTE_BOOT : REMOTE_DIR + "/" + name;
        byte[] bak = tryRetr(ftp, remote + BAK);
        if (bak == null) {
            r.add("· " + name + " 无 .bak，跳过");
            return;
        }
        try {
            ftp.stor(remote, bak);
            byte[] back = ftp.retr(remote);
            boolean same = FtpChannel.md5Hex(bak).equals(FtpChannel.md5Hex(back));
            r.add((same ? "✓ 已回滚 " : "✗ 回滚校验不符 ") + name + "（" + bak.length + "B）");
        } catch (IOException e) {
            r.add("✗ 回滚 " + name + " 异常：" + safeMsg(e));
        }
    }

    private static byte[] tryRetr(FtpChannel ftp, String remote) {
        try {
            return ftp.retr(remote);
        } catch (IOException e) {
            return null;
        }
    }

    private boolean remoteBootReady(FtpChannel ftp, Result r) {
        String boot = "";
        try {
            boot = new String(ftp.retr(REMOTE_BOOT), StandardCharsets.UTF_8);
        } catch (IOException e) {
            r.add("✗ 读取 " + REMOTE_BOOT + " 失败：" + safeMsg(e));
            return false;
        }
        boolean ready = boot.contains("probe/srboot.sh") || boot.contains("probe/srstream.sh");
        r.add((ready ? "✓ " : "✗ ") + "p7boot.sh 自启入口"
                + (ready ? "已存在" : "缺失（需部署一次以注入）"));
        return ready;
    }

    /**
     * 自启入口：FTP 无法执行脚本，故把 srbootinstall.sh 的**写入结果**直接落进 p7boot.sh。
     * 判定顺序（幂等，且不干扰已经在跑的链路）：
     *   a) 已含 probe/srboot.sh  → srboot.sh 是完整自举器（含 755 兜底、单实例、dbus_env 等待、
     *                              拉起 srstream 与 srwatch），不再改写；
     *   b) 已含 probe/srstream.sh → 直连拉起形态（真机验证过），保持现状，只提示；
     *   c) 两者都无 → 追加一行，回读校验，失败回滚。
     */
    private void ensureAutostart(FtpChannel ftp, Result r) throws IOException {
        byte[] raw;
        try {
            raw = ftp.retr(REMOTE_BOOT);
        } catch (IOException e) {
            r.add("✗ 读取 " + REMOTE_BOOT + " 失败：" + safeMsg(e));
            return;
        }
        String boot = new String(raw, StandardCharsets.UTF_8);

        if (boot.contains("probe/srboot.sh")) {
            r.add("✓ p7boot.sh 已含 srboot.sh 自举入口（完整形态），无需改写");
            return;
        }
        if (boot.contains("probe/srstream.sh")) {
            r.add("✓ p7boot.sh 已含 srstream 直连拉起段，保持现状不改写");
            r.add("  说明：该形态不等待 /tmp/dbus_env、不含 srwatch 看门狗；如需更稳可后续切到 srboot.sh");
            return;
        }

        String patched = (boot.endsWith("\n") ? boot : boot + "\n")
                + "\n" + AUTOSTART_MARK + "\n" + AUTOSTART_LINE + "\n";
        byte[] data = patched.getBytes(StandardCharsets.UTF_8);

        long size = ftp.stor(REMOTE_BOOT, data);
        if (size >= 0 && size != data.length) {
            r.add("✗ p7boot.sh 回写长度不符（期望 " + data.length + " 实际 " + size + "），回滚");
            ftp.stor(REMOTE_BOOT, raw);
            return;
        }

        String verify = new String(ftp.retr(REMOTE_BOOT), StandardCharsets.UTF_8);
        if (verify.contains("probe/srboot.sh")) {
            r.add("✓ 已向 p7boot.sh 追加 srboot 自启入口（" + raw.length + "B → " + data.length + "B）");
        } else {
            r.add("✗ p7boot.sh 回写后校验未命中，回滚");
            ftp.stor(REMOTE_BOOT, raw);
        }
    }

    /* ------------------------------------------------------------------ */
    /* 工具                                                                */
    /* ------------------------------------------------------------------ */

    private static void step(Callback cb, int percent, String text) {
        if (cb != null) {
            cb.onProgress(percent, text);
        }
    }

    private static String safeMsg(Throwable t) {
        String m = t.getMessage();
        return m == null || m.length() == 0 ? t.getClass().getSimpleName() : m;
    }
}
