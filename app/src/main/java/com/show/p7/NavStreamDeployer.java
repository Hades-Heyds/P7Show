package com.show.p7;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;

/**
 * 常驻推流脚本投送器（v2.2.8-beta56）
 *
 * 把 APK 内置的 assets/nav/p7nav.sh（导航 logcat 推流）与 assets/nav/p7car.sh
 * （车辆 dumpsys 推流）投送到 /data/local/tmp/p7nav，以 setsid 脱离 adb 会话拉起，
 * 由 NavStreamServer 在本机回环端口接收。
 *
 * 投送方式与 CarProbeDeployer 保持一致：base64 分块 echo 落盘 + toybox base64 -d 还原，
 * 不依赖 adb sync 通道。
 */
public final class NavStreamDeployer {

    private static final String TAG = "P7ShowStream";

    public static final String DIR = "/data/local/tmp/p7nav";
    private static final String NAV_SH = "p7nav.sh";
    private static final String CAR_SH = "p7car.sh";
    private static final String NAV_PID = "nav.pid";
    private static final String CAR_PID = "car.pid";
    private static final int ASSET_CHUNK = 2000;
    private static final int BATCH_CHUNKS = 4;

    private final Context context;
    private final AdbClient adb;
    private volatile String lastLog = "";
    private volatile boolean stopped;
    private Thread guard;

    /**
     * v2.2.8-beta69：数据流维度判活的哑火阈值。
     *
     * <p>脚本进程活着不等于数据在流：nc 连不上、导航过滤引擎降级、车况 dumpsys 被限制时，
     * 脚本照样躺在那儿不退出，pid 判活永远返回 true，看门狗永不重拉。此处补一道
     * "帧时间戳"判活，连续 {@link #STREAM_STALE_MS} 无新帧即判哑火并重拉。
     */
    private static final long STREAM_STALE_MS = 45000L;

    /** 接收端，用于取 navAt/carAt 帧新鲜度；未绑定则退化回纯进程判活。 */
    private volatile NavStreamServer stream;
    /** 最近一次由看门狗主动重拉的时间，重拉后给一个宽限期，避免刚拉起来就又被判哑火。 */
    private volatile long lastRestartAt;

    public NavStreamDeployer(Context context, AdbClient adb) {
        this.context = context;
        this.adb = adb;
    }

    public void bindStream(NavStreamServer stream) {
        this.stream = stream;
    }

    /**
     * 数据流判活：收到过帧、且距上一帧超过阈值，视为哑火。
     *
     * <p>从未收到过帧（at &lt;= 0）时不判哑火——那属于设备未就绪或初始部署失败，
     * 由进程判活与 deployIfNeeded 负责，避免无数据源时无限重拉。
     */
    private boolean streamStale(boolean nav) {
        NavStreamServer s = stream;
        if (s == null) return false;
        long at = nav ? s.lastNavAt() : s.lastCarAt();
        if (at <= 0) return false;
        long now = System.currentTimeMillis();
        if (now - lastRestartAt < STREAM_STALE_MS) return false;
        return now - at > STREAM_STALE_MS;
    }

    public String lastLog() {
        return lastLog;
    }

    /**
     * 复合 shell 命令统一走 {@code sh -c '...'} 包裹（v2.3.0beta12）。
     * 部分 P7 ROM 的 adbd 不解释 shell 元字符（见 AdbClient#probeEnvironment），旧实现把
     * {@code cd ...; S=; ... &}、{@code P=$(cat ...); if ...}、{@code printf ... >> tmp} 原样
     * 交给 execShell 时会被当普通参数直接 exec —— 脚本没落盘/没启动、判活恒假，表现为常驻
     * 取数「读不到数据」。内部脚本只用双引号，避免与外层单引号冲突。
     */
    private String execSh(String script, long timeoutMs) {
        String wrapped = "sh -c '" + script.replace("'", "'\\''") + "'";
        return adb.execShell(wrapped, timeoutMs);
    }

    private String execSh(String script) {
        return execSh(script, 5000L);
    }

    /** 幂等：脚本活着就直接返回，否则投送并拉起。 */
    public boolean deployIfNeeded() {
        try {
            boolean navAlive = alive(NAV_PID, NAV_SH);
            boolean carAlive = alive(CAR_PID, CAR_SH);
            // v2.2.8-beta65：脚本「活着」不等于「是最新的」。旧版只要进程在就返回 already_running，
            // 导致 APK 升级后车机上的脚本永远停在第一次投送的版本，之后所有脚本改动
            // （awk fflush、logcat -v epoch 探测）全部不生效——现场表现就是「改了也没用」。
            // 这里追加版本标记比对，版本不符则先停旧进程再覆盖重推。
            boolean navOk = navAlive && verOk("nav/" + NAV_SH, NAV_SH);
            boolean carOk = carAlive && verOk("nav/" + CAR_SH, CAR_SH);
            if (navOk && carOk) {
                lastLog = "already_running";
                Log.i(TAG, "deploy: already_running ver=" + assetVer("nav/" + NAV_SH));
                return true;
            }
            Log.i(TAG, "deploy: need push nav=" + navOk + "(alive=" + navAlive + ")"
                    + " car=" + carOk + "(alive=" + carAlive + ") assetVer=" + assetVer("nav/" + NAV_SH));
            if (!navOk && navAlive) stopScript(NAV_PID, NAV_SH);
            if (!carOk && carAlive) stopScript(CAR_PID, CAR_SH);
            execSh("mkdir -p " + DIR);
            if (!navOk && !push("nav/" + NAV_SH, NAV_SH)) return false;
            if (!carOk && !push("nav/" + CAR_SH, CAR_SH)) return false;
            execSh("chmod 755 " + DIR + "/" + NAV_SH + " " + DIR + "/" + CAR_SH);
            String out = execSh(startCommand());
            lastLog = (out == null ? "" : out.trim());
            Log.i(TAG, "deploy: start -> " + lastLog);
            sleepQuietly(1200L);
            navOk = alive(NAV_PID, NAV_SH);
            carOk = alive(CAR_PID, CAR_SH);
            if (!navOk || !carOk) {
                String tail = execSh("tail -n 5 " + DIR + "/nav.log " + DIR + "/car.log 2>/dev/null");
                lastLog = lastLog + " | " + (tail == null ? "" : tail.trim());
            }
            return navOk && carOk;
        } catch (Throwable t) {
            lastLog = "deploy_fail:" + t.getClass().getSimpleName() + ":" + t.getMessage();
            Log.w(TAG, "deploy failed: " + lastLog);
            return false;
        }
    }

    /** 启动：两条脚本各自 setsid 脱离当前 adb shell 会话，避免连接断开被带走。 */
    private String startCommand() {
        return "cd " + DIR + "; "
                + "S=; command -v setsid >/dev/null 2>&1 && S=setsid; "
                + "$S nohup sh " + DIR + "/" + NAV_SH + " " + NavStreamServer.NAV_PORT + " >/dev/null 2>&1 & "
                + "$S nohup sh " + DIR + "/" + CAR_SH + " " + NavStreamServer.CAR_PORT + " 1000 >/dev/null 2>&1 & "
                + "echo P7STARTED";
    }

    /** 脚本首部版本标记前缀，形如 `# VER=beta65`。 */
    private static final String VER_TAG = "# VER=";

    /** assets 内脚本自带版本标记；读不到返回空串（退回旧的「活着就不重推」行为）。 */
    private String assetVer(String assetPath) {
        InputStream in = null;
        BufferedReader r = null;
        try {
            in = context.getAssets().open(assetPath);
            r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String line;
            int n = 0;
            while ((line = r.readLine()) != null && n++ < 12) {
                String t = line.trim();
                if (t.startsWith(VER_TAG)) return t.substring(VER_TAG.length()).trim();
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (r != null) r.close(); } catch (Throwable ignored) { }
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
        return "";
    }

    /** 车机侧脚本的版本标记；文件不存在或老脚本无标记时返回空串。 */
    private String remoteVer(String script) {
        try {
            String out = adb.execShell("head -n 12 " + DIR + "/" + script);
            if (out == null) return "";
            int k = out.indexOf(VER_TAG);
            if (k < 0) return "";
            int nl = out.indexOf('\n', k);
            String line = nl < 0 ? out.substring(k) : out.substring(k, nl);
            return line.substring(VER_TAG.length()).trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 版本是否一致：车机侧标记非空且与 assets 完全相等，才认为无需重推。 */
    private boolean verOk(String assetPath, String script) {
        String want = assetVer(assetPath);
        if (want.length() == 0) return true;
        return want.equals(remoteVer(script));
    }

    /** 停掉旧版脚本：先校验 cmdline 第 2 段再 kill，避免误杀复用了同一 pid 的其它进程。 */
    private void stopScript(String pidFile, String script) {
        try {
            String want = DIR + "/" + script;
            execSh("P=$(cat " + DIR + "/" + pidFile + " 2>/dev/null); "
                    + "if [ -n \"$P\" ]; then A=$(tr \"\\0\" \"\\n\" < /proc/$P/cmdline 2>/dev/null | sed -n \"2p\"); "
                    + "if [ \"$A\" = \"" + want + "\" ]; then kill $P 2>/dev/null; kill -9 -- -$P 2>/dev/null; sleep 1; kill -9 $P 2>/dev/null; fi; fi; "
                    + "rm -f " + DIR + "/" + pidFile);
            Log.i(TAG, "stopScript " + script);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 存活判定：pid 文件 + kill -0 + /proc/&lt;pid&gt;/cmdline 校验脚本路径。
     *
     * <p>v2.2.8-beta64：仅凭 kill -0 会误判——脚本以 FATAL 退出后 pid 文件残留，
     * 该 pid 一旦被系统复用，看门狗就认为脚本还活着、永不重拉。此处按脚本自身
     * 单实例保护同款口径校验 cmdline 第 2 段，不一致即清理 pid 文件并判为未运行。
     */
    private boolean alive(String pidFile, String script) {
        try {
            String want = DIR + "/" + script;
            String out = execSh("P=$(cat " + DIR + "/" + pidFile + " 2>/dev/null); A=; "
                    + "if [ -n \"$P\" ]; then kill -0 $P 2>/dev/null && A=$(tr \"\\0\" \"\\n\" < /proc/$P/cmdline 2>/dev/null | sed -n \"2p\"); fi; "
                    + "if [ \"$A\" = \"" + want + "\" ]; then echo P7ALIVE:$P; "
                    + "else rm -f " + DIR + "/" + pidFile + "; fi");
            return out != null && out.contains("P7ALIVE:");
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean isAllRunning() {
        return alive(NAV_PID, NAV_SH) && alive(CAR_PID, CAR_SH);
    }

    /**
     * 保活看门狗：周期巡检，两个脚本任一消失即重新投送拉起。
     *
     * <p>v2.2.8-beta69：判活从"进程在不在"扩展为"进程在 + 数据在流"。进程存活但
     * 对应流连续无帧时，先按单实例保护口径停掉该路脚本，再交给 deployIfNeeded 重拉，
     * 用重启强制重建 nc 连接。
     */
    public void startGuard(final long periodMs) {
        if (guard != null) {
            return;
        }
        guard = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stopped) {
                    sleepQuietly(periodMs);
                    if (stopped) return;
                    try {
                        boolean navAlive = alive(NAV_PID, NAV_SH);
                        boolean carAlive = alive(CAR_PID, CAR_SH);
                        // beta36-2：p7nav.sh 每轮（约 4s）输出一行心跳，navAt 持续刷新；因此「45s 无新行」可以可靠地
                        // 区分「脚本活着但暂无导航日志」(有心跳，不误杀) 与「推流/脚本真挂了」(无心跳，重拉)。
                        boolean navStale = navAlive && streamStale(true);
                        boolean carStale = carAlive && streamStale(false);
                        if (navStale) {
                            Log.w(TAG, "guard: nav stream stale, restart nav");
                            stopScript(NAV_PID, NAV_SH);
                        }
                        if (carStale) {
                            Log.w(TAG, "guard: car stream stale, restart car");
                            stopScript(CAR_PID, CAR_SH);
                        }
                        if (navStale || carStale) {
                            lastRestartAt = System.currentTimeMillis();
                        }
                        if (!navAlive || !carAlive || navStale || carStale) {
                            deployIfNeeded();
                        }
                    } catch (Throwable ignored) {
                        // 保活线程不能死
                    }
                }
            }
        }, "p7-stream-guard");
        guard.setDaemon(true);
        guard.start();
    }

    public void stop() {
        stopped = true;
        try {
            execSh("for f in " + NAV_PID + " " + CAR_PID + "; do "
                    + "P=$(cat " + DIR + "/$f 2>/dev/null); [ -n \"$P\" ] && kill $P 2>/dev/null; "
                    + "rm -f " + DIR + "/$f; done");
        } catch (Throwable ignored) {
        }
    }

    private boolean push(String asset, String dest) {
        byte[] data = readAsset(asset);
        if (data == null || data.length == 0) {
            lastLog = "asset_missing:" + asset;
            return false;
        }
        if (CAR_SH.equals(dest)) {
            data = syncCarPat(data);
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

    /**
     * v2.3.0beta13：投送前把 p7car.sh 的 PAT 过滤表改写成 AdbClient.GREP_PAT 同一份字段集。
     * 常驻流与轮询的字段（灯光/车窗/车门/胎压/档位/车速等）由此在投送时强制对齐，
     * 以后改 GREP_PAT 不必再手工同步脚本，杜绝两边字段漂移导致「常驻流少字段」。
     */
    private static byte[] syncCarPat(byte[] data) {
        try {
            String s = new String(data, "UTF-8");
            String pat = AdbClient.grepPat();
            if (pat == null || pat.length() == 0 || !s.contains("PAT='")) return data;
            String out = s.replaceAll("(?m)^PAT='[^\\r\\n]*'",
                    java.util.regex.Matcher.quoteReplacement("PAT='" + pat + "'"));
            return out.equals(s) ? data : out.getBytes("UTF-8");
        } catch (Throwable t) {
            return data;
        }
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
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(8192);
            byte[] chunk = new byte[4096];
            int read;
            while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
            return buffer.toByteArray();
        } catch (Throwable t) {
            lastLog = "asset_fail:" + name + ":" + t.getMessage();
            return null;
        } finally {
            try {
                if (in != null) in.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
