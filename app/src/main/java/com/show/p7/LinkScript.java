package com.show.p7;

import android.content.Context;
import android.util.Log;

import com.xpeng.p7show.FtpChannel;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 仪表侧资产投送器（方案 v1.0 需求 3，v1.1 修订）。
 *
 * <p>投送策略：
 * <ol>
 *   <li>先经短命令 {@code md5sum} 比对远端指纹，一致则跳过（幂等，避免重复搬运）；</li>
 *   <li>首选 FTP 2221 {@code STOR}（新建即 644，经 {@code sh} 调用，不依赖执行位）；</li>
 *   <li><b>v1.1 硬约束</b>：FTP 不支持写（只有 RETR / 无 STOR / STOR 回 5xx）时
 *       <b>只写日志并继续流程</b>，<b>禁止</b>回退为经 30510 的 base64 分片上传——
 *       分片是天然长命令，会占满串行闸门把 30510 通道堵死，正是一键还原失效的根因；</li>
 *   <li>投送完成后用 {@code wc -c} / {@code md5sum} / {@code sh -n} 三条短命令校验。</li>
 * </ol>
 *
 * <p>本类同时为 {@link MmRpcDeployer} / {@link SrChejiDeployer} 提供资产与配置投送能力，
 * 保证「部署/撤销/还原」全链路都不再出现 30510 长命令。
 */
public final class LinkScript {

    private static final String TAG = "LinkScript";

    /** p7setup.sh 在 APK 内的路径。 */
    public static final String ASSET = "link/p7setup.sh";
    /** p7setup.sh 在仪表侧的绝对路径。 */
    public static final String REMOTE = LinkCmd.SCRIPT;
    /** p7setup.sh 相对 FTP 根（/data）的路径。 */
    public static final String FTP_REMOTE = "p7assist/p7setup.sh";
    /** 仪表 FTP 端口。 */
    public static final int FTP_PORT = 2221;

    /** FTP 不支持写时的固定日志标记（明确写出不回退）。 */
    public static final String FALLBACK_TAG = "FTP_STOR_UNSUPPORTED, fallback=none";
    /** 给用户看的固定说明。 */
    public static final String NO_FALLBACK_NOTE =
            "FTP 2221 不支持 STOR：本次只记日志、不投送，流程继续（已禁止回退 30510 base64 分片上传）";

    /* --------------------------- 只读校验短命令（均 ≤ 40 字节） --------------------------- */

    private static final String CMD_MD5 = "md5sum " + REMOTE;
    private static final String CMD_WC = "wc -c <" + REMOTE;
    private static final String CMD_SYN = "sh -n " + REMOTE;
    private static final String CMD_VERIFY = "sh " + REMOTE + " v";

    private LinkScript() {
        // 工具类
    }

    /** 投送结果。 */
    public static final class Result {
        public boolean ok;
        /** already / ftp / ftp-fail / asset-missing。 */
        public String mode = "";
        /** 是否发生过分片回退（v1.1 恒为 false，保留字段兼容旧调用方与文案）。 */
        public boolean fallback;
        public int bytes;
        public String localMd5 = "";
        public String remoteMd5 = "";
        public int remoteBytes = -1;
        public boolean syntaxOk;
        public String note = "";
        public final List<String> steps = new ArrayList<String>();

        public String summary() {
            StringBuilder sb = new StringBuilder(180);
            sb.append(ok ? "ok" : "FAIL");
            sb.append(" mode=").append(mode.length() == 0 ? "-" : mode);
            sb.append(" bytes=").append(bytes);
            sb.append(" remote=").append(remoteBytes);
            sb.append(" md5=").append(shortMd5(localMd5)).append('/').append(shortMd5(remoteMd5));
            sb.append(" syntax=").append(syntaxOk ? "ok" : "bad");
            if (fallback) {
                sb.append(" (").append(FALLBACK_TAG).append(')');
            }
            if (note.length() > 0) {
                sb.append(" note=").append(note);
            }
            return sb.toString();
        }
    }

    /**
     * 投送 p7setup.sh 并做三校验。
     *
     * <p>FTP 不可写时返回 {@code ok=false}、{@code mode=ftp-fail}，但<b>不抛异常、不阻塞</b>：
     * 调用方继续发短命令，脚本不在位时由脚本缺失原因自然暴露。
     */
    public static Result deploy(Context ctx) {
        Result r = new Result();
        byte[] data = readAsset(ctx);
        if (data == null || data.length == 0) {
            r.note = "assets/" + ASSET + " 缺失或为空";
            r.mode = "asset-missing";
            r.steps.add("asset| MISSING");
            Log.e(TAG, "deploy| " + r.note);
            return r;
        }
        data = toLf(data);
        r.bytes = data.length;
        r.localMd5 = md5Hex(data);
        r.steps.add("asset| bytes=" + data.length + " md5=" + r.localMd5);
        /* v2.3.0beta10：投送与校验统一使用前端保存的仪表连接配置（地址/端口/账号/密码/PASV） */
        try {
            LinkCmd.setHost(SrChejiDeployer.cfgHost(ctx));
        } catch (Throwable ignore) {
        }

        // 1) 远端 md5 比对：一致则跳过搬运
        String remote = firstMd5(out(safeShort(CMD_MD5)));
        r.remoteMd5 = remote;
        if (remote.length() > 0 && remote.equalsIgnoreCase(r.localMd5)) {
            r.mode = "already";
            r.steps.add("remote| md5 一致，跳过投送");
            r.steps.add("verify| " + verifyFinal(r));
            r.ok = r.syntaxOk && r.remoteBytes == r.bytes;
            Log.i(TAG, "deploy| already " + r.summary());
            return r;
        }

        // 2) FTP STOR（唯一投送通道）
        String ftpErr = "";
        try {
            FtpChannel ftp = new FtpChannel(SrChejiDeployer.cfgHost(ctx), SrChejiDeployer.cfgFtpPort(ctx));
            try {
                ftp.setAuth(SrChejiDeployer.cfgFtpUser(ctx), SrChejiDeployer.cfgFtpPass(ctx));
                ftp.setPassive(SrChejiDeployer.cfgPasv(ctx));
                ftp.open(4000);
                long n = ftp.stor(FTP_REMOTE, data);
                r.steps.add("ftp| stor bytes=" + n);
                r.mode = "ftp";
            } finally {
                try {
                    ftp.close();
                } catch (Throwable ignore) {
                    // 忽略关闭异常
                }
            }
        } catch (Throwable t) {
            ftpErr = safe(t);
        }
        if (ftpErr.length() > 0) {
            // v1.1：只写日志，禁止回退分片
            r.mode = "ftp-fail";
            r.fallback = false;
            r.ok = false;
            r.note = NO_FALLBACK_NOTE + "（" + ftpErr + "）";
            r.steps.add("ftp| FAIL " + ftpErr);
            Log.w(TAG, "deploy| " + FALLBACK_TAG + " reason=" + ftpErr);
            return r;
        }

        // 3) 三校验：字节数 / 指纹 / 语法
        r.steps.add("verify| " + verifyFinal(r));
        r.ok = r.syntaxOk && r.remoteBytes == r.bytes;
        Log.i(TAG, "deploy| " + r.summary());
        return r;
    }

    /**
     * 投送任意 APK 资产到仪表（FTP 唯一通道，失败只记日志不抛）。
     *
     * @param ctx       Context
     * @param asset     APK 内路径，如 {@code sr_probe/srstream.sh}
     * @param ftpRemote 相对 FTP 根（/data）的路径，如 {@code p7assist/probe/srstream.sh}
     * @param log       调用方日志收集器，可为 null
     * @return 是否投送成功
     */
    public static boolean pushAsset(Context ctx, String asset, String ftpRemote, List<String> log) {
        byte[] data = readAssetPath(ctx, asset);
        if (data == null || data.length == 0) {
            addLog(log, "ftp| asset 缺失：" + asset);
            return false;
        }
        return push(ftpRemote, toLf(data), log);
    }

    /**
     * 投送二进制资产（不做 LF 转换，如 srfwd）。
     */
    public static boolean pushBinaryAsset(Context ctx, String asset, String ftpRemote, List<String> log) {
        byte[] data = readAssetPath(ctx, asset);
        if (data == null || data.length == 0) {
            addLog(log, "ftp| asset 缺失：" + asset);
            return false;
        }
        return push(ftpRemote, data, log);
    }

    /**
     * 投送文本内容（配置类文件，如 link.conf / mmconf）。
     */
    public static boolean pushText(String ftpRemote, String text, List<String> log) {
        if (text == null) {
            return false;
        }
        return push(ftpRemote, text.getBytes(LINK_CHARSET), log);
    }

    /**
     * beta21：返回「本次投送实际写入仪表侧的字节」。assets 与 {@link #pushAsset} 走同一条
     * {@link #toLf} 归一，所以拿它算出的 md5/长度就是仪表侧应有的落盘口径；
     * 部署器据此做内容级回读校验，替代「SIZE &gt; 0 即合格」。
     */
    public static byte[] assetPayload(Context ctx, String asset) {
        byte[] data = readAssetPath(ctx, asset);
        if (data == null || data.length == 0) {
            return null;
        }
        return toLf(data);
    }

    /** 文本投送的字节口径（与 {@link #pushText} 一致），供回读比对。 */
    public static byte[] textPayload(String text) {
        return text == null ? null : text.getBytes(LINK_CHARSET);
    }

    /**
     * 从仪表侧回读文件内容（FTP RETR）。不可达或文件不存在返回 null。
     * 与 {@link #pushAsset} 配合可实现「投送 → 回读 → 逐字节比对」的强校验。
     */
    public static byte[] readBack(String ftpRemote) {
        FtpChannel ftp = null;
        try {
            ftp = new FtpChannel(LinkCmd.HOST, FTP_PORT);
            ftp.open(4000);
            return ftp.retr(ftpRemote);
        } catch (Throwable t) {
            Log.w(TAG, "readback| " + ftpRemote + " reason=" + safe(t));
            return null;
        } finally {
            if (ftp != null) {
                try {
                    ftp.close();
                } catch (Throwable ignore) {
                    // 忽略关闭异常
                }
            }
        }
    }

    private static boolean push(String ftpRemote, byte[] data, List<String> log) {
        try {
            FtpChannel ftp = new FtpChannel(LinkCmd.HOST, FTP_PORT);
            try {
                ftp.open(4000);
                try {
                    ftp.mkd(parentOf(ftpRemote));
                } catch (Throwable ignore) {
                    // 目录已存在或无权限：交给 STOR 结果判定
                }
                long n = ftp.stor(ftpRemote, data);
                addLog(log, "ftp| stor " + ftpRemote + " bytes=" + n);
                return n > 0;
            } finally {
                try {
                    ftp.close();
                } catch (Throwable ignore) {
                    // 忽略关闭异常
                }
            }
        } catch (Throwable t) {
            // v1.1：失败只记日志，绝不回退 30510 分片
            addLog(log, "ftp| FAIL " + ftpRemote + " " + FALLBACK_TAG + " reason=" + safe(t));
            Log.w(TAG, "push| " + FALLBACK_TAG + " path=" + ftpRemote + " reason=" + safe(t));
            return false;
        }
    }

    /**
     * 经短命令入口校验仪表侧资产（存在性 + 语法），返回 {@code sh p7setup.sh v} 单行 KV。
     */
    public static String verifyRemote() {
        return out(safeShort(CMD_VERIFY));
    }

    /**
     * 静态自检：不改仪表状态，只校验命令长度与资产是否可用。
     */
    public static Result check() {
        Result r = new Result();
        String[] cmds = {CMD_MD5, CMD_WC, CMD_SYN, CMD_VERIFY,
                LinkCmd.CMD_START, LinkCmd.CMD_STOP, LinkCmd.CMD_STATUS,
                LinkCmd.CMD_RESTORE_SR, LinkCmd.CMD_RESTORE_MM, LinkCmd.CMD_CUT_AUTOBOOT};
        boolean shortOk = true;
        for (String c : cmds) {
            int n = c.getBytes(LINK_CHARSET).length;
            if (n > LinkCmd.MAX_SHORT_BYTES) {
                shortOk = false;
                r.steps.add("short| TOO_LONG " + n + " " + c);
            }
        }
        r.mode = "check";
        r.syntaxOk = shortOk;
        r.fallback = false;
        r.ok = shortOk;
        r.note = shortOk ? "全部短命令 ≤ " + LinkCmd.MAX_SHORT_BYTES + " 字节" : "存在超长短命令";
        return r;
    }

    /** 投送后三校验：字节数 / 指纹 / 语法（三条短命令，逐条独立 RPC）。 */
    private static String verifyFinal(Result r) {
        String wc = out(safeShort(CMD_WC)).trim();
        r.remoteBytes = firstInt(wc);
        String md5 = firstMd5(out(safeShort(CMD_MD5)));
        if (md5.length() > 0) {
            r.remoteMd5 = md5;
        }
        LinkCmd.R syn = safeShort(CMD_SYN);
        // sh -n 通过时回到空包（无输出），判据是「无 RPC 异常且回包为空」
        r.syntaxOk = syn != null && syn.err.length() == 0 && syn.out.trim().length() == 0;
        return "bytes=" + r.remoteBytes + " md5=" + shortMd5(r.remoteMd5) + " syntax=" + (r.syntaxOk ? "ok" : "bad");
    }

    private static LinkCmd.R safeShort(String cmd) {
        try {
            return LinkCmd.execShort(cmd);
        } catch (Throwable t) {
            Log.w(TAG, "short| FAIL cmd=\"" + cmd + "\" err=" + safe(t));
            return null;
        }
    }

    private static String out(LinkCmd.R r) {
        return (r == null || r.out == null) ? "" : r.out;
    }

    private static byte[] readAsset(Context ctx) {
        return readAssetPath(ctx, ASSET);
    }

    private static byte[] readAssetPath(Context ctx, String path) {
        if (ctx == null) {
            return null;
        }
        InputStream in = null;
        try {
            in = ctx.getAssets().open(path);
            return readAll(in);
        } catch (Throwable t) {
            Log.w(TAG, "asset| FAIL " + path + " " + safe(t));
            return null;
        } finally {
            close(in);
        }
    }

    private static byte[] readAll(InputStream in) {
        if (in == null) {
            return null;
        }
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 统一转 LF：避免 CRLF 让远端 sh 报错。 */
    private static byte[] toLf(byte[] src) {
        if (src == null) {
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(src.length);
        for (int i = 0; i < src.length; i++) {
            byte b = src[i];
            if (b == '\r') {
                if (i + 1 < src.length && src[i + 1] == '\n') {
                    continue;
                }
                bos.write('\n');
            } else {
                bos.write(b);
            }
        }
        return bos.toByteArray();
    }

    private static String parentOf(String remote) {
        int i = remote.lastIndexOf('/');
        return i > 0 ? remote.substring(0, i) : remote;
    }

    private static void addLog(List<String> log, String line) {
        if (log != null && line != null) {
            log.add(line);
        }
        Log.i(TAG, line);
    }

    private static void close(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (Throwable ignore) {
                // 忽略
            }
        }
    }

    private static final java.nio.charset.Charset LINK_CHARSET = java.nio.charset.Charset.forName("UTF-8");

    private static String md5Hex(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 取回包中第一个 32 位 md5（md5sum 输出形如 {@code <md5>  <file>}）。 */
    private static String firstMd5(String out) {
        if (out == null) {
            return "";
        }
        String[] parts = out.trim().split("[\\s]+");
        for (String p : parts) {
            String t = p.trim();
            if (t.length() == 32 && t.matches("[0-9a-fA-F]{32}")) {
                return t.toLowerCase();
            }
        }
        return "";
    }

    private static int firstInt(String out) {
        if (out == null) {
            return -1;
        }
        String[] parts = out.trim().split("[\\s]+");
        for (String p : parts) {
            if (p.matches("\\d+")) {
                try {
                    return Integer.parseInt(p);
                } catch (Throwable ignore) {
                    return -1;
                }
            }
        }
        return -1;
    }

    private static String shortMd5(String md5) {
        if (md5 == null || md5.length() == 0) {
            return "-";
        }
        return md5.length() > 8 ? md5.substring(0, 8) : md5;
    }

    private static String safe(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ":" + m);
    }
}
