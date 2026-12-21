package com.show.p7;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 车机常驻取数代理投送器（v2.2.8-beta1）。
 *
 * <p>把 APK 内置的 {@code assets/carprobe/carprobe.jar} 与 {@code p7carprobe.sh} 投送到车机
 * {@code /data/local/tmp/p7carprobe}（shell 可写、不触碰车辆前景层与自愈路径），再以 shell 身份
 * 用 {@code setsid app_process} 拉起常驻进程。整个过程只读车辆属性，不安装 APK、不改版本。
 *
 * <p>投送采用 base64 分块 + {@code toybox base64 -d} 还原，避免依赖 adb sync 通道。
 */
public final class CarProbeDeployer {

    public static final String DIR = "/data/local/tmp/p7carprobe";
    public static final String JAR = DIR + "/carprobe.jar";
    public static final String SH = DIR + "/p7carprobe.sh";
    public static final String PID = DIR + "/agent.pid";
    public static final String LOG = DIR + "/probe.log";

    private static final int ASSET_CHUNK = 2000;
    private static final int BATCH_CHUNKS = 4;

    private final Context context;
    private final AdbClient adb;
    private volatile String lastLog = "";

    public CarProbeDeployer(Context context, AdbClient adb) {
        this.context = context;
        this.adb = adb;
    }

    public String lastLog() { return lastLog == null ? "" : lastLog; }

    /**
     * 复合 shell 命令统一走 {@code sh -c '...'} 包裹（v2.3.0beta12）。
     *
     * <p>部分 P7 ROM 的 adbd 不解释 shell 元字符（见 AdbClient#probeEnvironment：管道/分号/重定向
     * 会被当普通参数直接 exec），旧实现把 {@code P=$(cat ...); if ...}、{@code echo -n ... >> tmp}
     * 原样交给 execShell，结果文件根本没写、判活恒假、投送 size_mismatch —— 这是常驻取数
     * 「装上了却读不到数据」的根因之一。内部脚本只用双引号，避免与外层单引号冲突。</p>
     */
    private String execSh(String script, long timeoutMs) {
        String wrapped = "sh -c '" + script.replace("'", "'\\''") + "'";
        return adb.execShell(wrapped, timeoutMs);
    }

    private String execSh(String script) {
        return execSh(script, 5000L);
    }

    /** 幂等部署：代理已在跑则直接返回 true，否则投送并拉起。 */
    public boolean deployIfNeeded() {
        try {
            if (isRunning()) {
                lastLog = "already_running";
                return true;
            }
            execSh("mkdir -p " + DIR);
            if (!push("carprobe/carprobe.jar", "carprobe.jar")) return false;
            if (!push("carprobe/p7carprobe.sh", "p7carprobe.sh")) return false;
            execSh("chmod 755 " + SH);
            String out = execSh("sh " + SH);
            lastLog = out == null ? "" : out.trim();
            sleepQuietly(700L);
            boolean ok = isRunning();
            if (!ok) {
                String tail = adb.execShell("tail -n 5 " + LOG);
                lastLog = lastLog + " | " + (tail == null ? "" : tail.trim());
            }
            return ok;
        } catch (Throwable t) {
            lastLog = "deploy_fail:" + t.getClass().getSimpleName() + ":" + t.getMessage();
            return false;
        }
    }

    /** 代理进程是否存活（读 pid 文件后 kill -0 探测）。 */
    public boolean isRunning() {
        try {
            String out = execSh("P=$(cat " + PID + " 2>/dev/null); "
                    + "if [ -n \"$P\" ]; then kill -0 $P 2>/dev/null && echo P7ALIVE:$P; fi");
            return out != null && out.contains("P7ALIVE:");
        } catch (Throwable t) {
            return false;
        }
    }

    /** 停止代理（调试用）。 */
    public void stop() {
        try {
            execSh("P=$(cat " + PID + " 2>/dev/null); "
                    + "if [ -n \"$P\" ]; then kill $P 2>/dev/null; fi; rm -f " + PID);
        } catch (Throwable ignored) { }
    }

    /** 取代理最近若干行日志，便于前端/诊断展示。 */
    public String tail(int lines) {
        try {
            String out = adb.execShell("tail -n " + Math.max(1, lines) + " " + LOG);
            return out == null ? "" : out.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    // ------------------------------------------------------------------ push

    private boolean push(String asset, String dest) {
        byte[] data = readAsset(asset);
        if (data == null || data.length == 0) {
            lastLog = "asset_missing:" + asset;
            return false;
        }
        String b64 = android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP);
        String tmp = DIR + "/" + dest + ".b64";
        execSh("rm -f " + tmp);
        int off = 0;
        while (off < b64.length()) {
            StringBuilder cmd = new StringBuilder(9000);
            int written = 0;
            while (written < BATCH_CHUNKS && off < b64.length()) {
                int end = Math.min(b64.length(), off + ASSET_CHUNK);
                /* base64 字符集仅 A-Za-z0-9+/=，无需引号，可直接拼进 sh -c */
                cmd.append("printf %s ").append(b64, off, end).append(" >> ").append(tmp).append("; ");
                off = end;
                written++;
            }
            execSh(cmd.toString());
        }
        execSh("toybox base64 -d " + tmp + " > " + DIR + "/" + dest + " && rm -f " + tmp);
        sleepQuietly(120L);
        long remote = remoteSize(dest);
        if (remote != data.length) {
            lastLog = "size_mismatch:" + dest + " remote=" + remote + " local=" + data.length;
            return false;
        }
        return true;
    }

    private long remoteSize(String dest) {
        try {
            String out = execSh("stat -c %s " + DIR + "/" + dest + " 2>/dev/null");
            if (out == null) return -1;
            String digits = out.replaceAll("[^0-9]", "");
            return digits.length() == 0 ? -1 : Long.parseLong(digits);
        } catch (Throwable t) {
            return -1;
        }
    }

    private byte[] readAsset(String name) {
        InputStream in = null;
        try {
            in = context.getAssets().open(name);
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(32768);
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
            return buffer.toByteArray();
        } catch (Throwable t) {
            return null;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
