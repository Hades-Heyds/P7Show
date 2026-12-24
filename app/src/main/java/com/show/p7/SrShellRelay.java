package com.show.p7;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * v2.3.0beta42：SR 回传方向的 shell 监听中继（解决「仪表 srfwd → 车机 App 7000」握手被 UID 拦截）。
 *
 * <p>背景：车机系统按 UID 拦截普通 App（如 UID 10107）访问仪表内网时，不仅 App 主动连仪表会失败，
 * 仪表 srfwd 主动连车机 App 监听的 7000 也会因 App 的 SYN-ACK 出站被挡而超时
 * （现场 srfwd.log：{@code dial tcp 172.20.1.45:7000: i/o timeout}）。而本机 ADB shell（UID 2000）
 * 访问仪表正常、也能在本机监听端口。
 *
 * <p>方案：由 App 通过 {@link AdbTunnel} 在本机 adbd 上开一条常驻 shell 会话执行
 * {@code /data/local/tmp/p7srrelay.sh <目标端口>}，脚本以 shell 身份在车机
 * {@code 0.0.0.0:7003} 监听；收到仪表 srfwd 的连接后，把单向帧流
 * {@code toybox nc -l -p 7003 | toybox nc -q 1 127.0.0.1 <App 接收端口>} 送给本机 App 的
 * {@link SrReceiverService}。随后部署器把 {@code /data/sr/port} 写为 {@link #RELAY_PORT}（7003），
 * 仪表 srfwd 便改为拨 shell 监听端口，帧经 127.0.0.1 进入 App。
 *
 * <p>约束：
 * <ul>
 *   <li>不改仪表开机自启/rc.local/p7boot.sh；车机侧只写 /data/local/tmp/p7srrelay.sh 运行期脚本；</li>
 *   <li>只在 App 访问仪表实际走 ADB 隧道（或用户强制 adb 模式）时启用；普通车直连路径不变；</li>
 *   <li>不依赖 busybox、FIFO、iptables 或 root：只用本机 adbd shell + toybox nc + toybox base64。</li>
 * </ul>
 */
public final class SrShellRelay {

    private static final String TAG = "SrShellRelay";

    /** 车机 shell 监听端口（仪表 srfwd 回连目标；写入 /data/sr/port）。 */
    public static final int RELAY_PORT = 7003;

    private static final String PREF = "sr_shell_relay";
    private static final String KEY_ENABLED = "enabled";
    private static final String REMOTE_SCRIPT = "/data/local/tmp/p7srrelay.sh";

    /**
     * 车机侧 relay 脚本（由 App 经 ADB shell 写入 /data/local/tmp）。
     *
     * <p>beta42 r2：改用 toybox {@code nc -L}（server mode：常驻监听 + 每个入站连接 fork 一个
     * {@code toybox nc -q 1 127.0.0.1 <target>} 子进程处理），不再用单连接管道循环：
     * <ul>
     *   <li>监听 socket 常驻，不会因一次连接断开/健康探测而进入 1.3s 空档；</li>
     *   <li>启动只需按 pidfile 杀掉旧 server 及其子进程（O(1)），不再逐个 /proc 扫 cmdline（旧版启动约 2s）；</li>
     *   <li>pidfile 记录 exec 后的 nc server pid；{@code stop} 模式可精确清理。</li>
     * </ul>
     */
    private static final String SCRIPT =
            "#!/system/bin/sh\n" +
            "# P7Show SR shell relay: meter srfwd -> car shell listener (persistent) -> 127.0.0.1:<target>\n" +
            "LP=" + RELAY_PORT + "\n" +
            "PIDF=/data/local/tmp/p7srrelay.pid\n" +
            "TP=\"$1\"\n" +
            "stop_old() {\n" +
            "  if [ -f \"$PIDF\" ]; then\n" +
            "    old=$(cat \"$PIDF\" 2>/dev/null)\n" +
            "    case \"$old\" in\n" +
            "      ''|*[!0-9]*) ;;\n" +
            "      *)\n" +
            "        toybox pkill -9 -P \"$old\" 2>/dev/null\n" +
            "        kill -9 \"$old\" 2>/dev/null\n" +
            "        ;;\n" +
            "    esac\n" +
            "  fi\n" +
            "  rm -f \"$PIDF\" 2>/dev/null\n" +
            "}\n" +
            "stop_old\n" +
            "[ \"$TP\" = \"stop\" ] && exit 0\n" +
            "echo $$ > \"$PIDF\"\n" +
            "exec toybox nc -L -p \"$LP\" toybox nc -q 1 127.0.0.1 \"$TP\"\n";

    private static final Object LOCK = new Object();
    private static volatile Thread sThread;
    private static volatile AdbTunnel.TunnelStream sStream;
    private static volatile int sTargetPort = 0;
    private static volatile boolean sRunning = false;
    private static volatile boolean sListenerReady = false;
    private static volatile String sLastError = "";
    private static volatile long sGeneration = 0L;

    private SrShellRelay() {
    }

    private static SharedPreferences prefs(Context ctx) {
        Context app = ctx.getApplicationContext();
        return (app == null ? ctx : app).getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** 是否已启用 shell 中继（部署时按隧道条件置位并持久化）。 */
    public static boolean isEnabled(Context ctx) {
        if (ctx == null) {
            return false;
        }
        try {
            return prefs(ctx).getBoolean(KEY_ENABLED, false);
        } catch (Throwable t) {
            return false;
        }
    }

    public static void setEnabled(Context ctx, boolean on) {
        if (ctx == null) {
            return;
        }
        try {
            prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply();
        } catch (Throwable t) {
            Log.w(TAG, "setEnabled: " + t);
        }
        if (!on) {
            stop(ctx);
        }
    }

    /**
     * 部署决策：App 访问仪表实际走 ADB 隧道（强制 adb 模式，或本次 30510 探活走了隧道）时，
     * SR 回传也改用 shell 监听中继；普通直连成功（lastTransport=direct）不启用。
     */
    public static boolean shouldUse(Context ctx) {
        if (ctx == null || !AdbTunnel.allowed(ctx)) {
            return false;
        }
        if ("adb".equals(AdbTunnel.mode())) {
            return true;
        }
        return "adb".equals(AdbTunnel.lastTransport());
    }

    /** 中继 shell 监听是否已就绪（线程活着且 127.0.0.1:7003 探测可达）。 */
    public static boolean isRunning() {
        return sRunning && sListenerReady;
    }

    public static int targetPort() {
        return sTargetPort;
    }

    public static String lastError() {
        String e = sLastError;
        return e == null ? "" : e;
    }

    /** 状态摘要（日志/自检用）。 */
    public static String statusText() {
        return "enabled=" + sRunning + " ready=" + sListenerReady + " listen=" + RELAY_PORT
                + " target=" + (sTargetPort > 0 ? sTargetPort : "-")
                + (sLastError.length() > 0 ? (" err=" + sLastError) : "");
    }

    /**
     * 确保 shell 中继在 {@link #RELAY_PORT} 监听并把帧转发到 {@code 127.0.0.1:localTargetPort}。
     * 同步等待最多约 3.5s 让脚本就位/监听就绪；返回是否可用。失败原因见 {@link #lastError()}。
     */
    public static boolean ensureStarted(Context ctx, final int localTargetPort) {
        if (ctx == null || localTargetPort <= 0 || localTargetPort > 65535) {
            return false;
        }
        if (!isEnabled(ctx)) {
            return false;
        }
        if (!AdbTunnel.allowed(ctx)) {
            sLastError = "ADB 隧道为 direct 模式，shell 中继不可用";
            return false;
        }
        final Context app = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
        long gen;
        synchronized (LOCK) {
            if (sRunning && sThread != null && sThread.isAlive() && sTargetPort == localTargetPort) {
                if (sListenerReady) {
                    return true;
                }
                gen = sGeneration;
            } else {
                sGeneration++;
                gen = sGeneration;
                closeStreamLocked();
                if (sThread != null) {
                    sThread.interrupt();
                }
                sTargetPort = localTargetPort;
                sListenerReady = false;
                sRunning = true;
                sLastError = "";
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        relayLoop(app, localTargetPort, gen);
                    }
                }, "sr-shell-relay");
                t.setDaemon(true);
                sThread = t;
                t.start();
            }
        }
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            if (sListenerReady) {
                return true;
            }
            long g = sGeneration;
            if (g != gen && !sListenerReady) {
                return false;
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return sListenerReady;
    }

    /** 关闭本机中继线程并尽力通知车机脚本杀掉旧监听（异步，不阻塞调用方）。 */
    public static void stop(Context ctx) {
        synchronized (LOCK) {
            sGeneration++;
            closeStreamLocked();
            if (sThread != null) {
                sThread.interrupt();
                sThread = null;
            }
            sRunning = false;
            sListenerReady = false;
            sTargetPort = 0;
        }
        final Context app = ctx == null ? null
                : (ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext());
        if (app != null) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        execQuick(app, "sh " + REMOTE_SCRIPT + " stop", 2500L);
                    } catch (Throwable ignore) {
                        // 脚本不存在/ADB 不可用均忽略
                    }
                }
            }, "sr-shell-relay-stop");
            t.setDaemon(true);
            t.start();
        }
    }

    private static void closeStreamLocked() {
        AdbTunnel.TunnelStream ts = sStream;
        sStream = null;
        if (ts != null) {
            try {
                ts.close();
            } catch (Throwable ignore) {
                // ignore
            }
        }
    }

    private static void relayLoop(final Context app, final int targetPort, final long gen) {
        boolean scriptReady = false;
        while (gen == sGeneration && isEnabled(app)) {
            AdbTunnel.TunnelStream ts = null;
            boolean ready = false;
            try {
                if (!scriptReady) {
                    if (!deployScript(app)) {
                        throw new IOException("车机 shell 脚本投送失败/回读不符");
                    }
                    scriptReady = true;
                }
                ts = AdbTunnel.openShellStream(app, "sh " + REMOTE_SCRIPT + " " + targetPort, 6000);
                synchronized (LOCK) {
                    if (gen != sGeneration) {
                        try {
                            ts.close();
                        } catch (Throwable ignore) {
                        }
                        return;
                    }
                    sStream = ts;
                }
                try {
                    ts.setReadTimeout(800);
                } catch (Throwable ignore) {
                }
                /* beta42 r2：就绪判定改为非侵入式——读车机 /proc/net/tcp{,6} 看 7003 是否 LISTEN，
                 * 不再连 7003 探活（旧 probe 会打断单连接管道且 startup 期探测完就永久放弃）。
                 * toybox nc -L 是常驻多连接 server；最多等 6s，未就绪关闭流由外层循环重启重试。 */
                long deadline = System.currentTimeMillis() + 6000L;
                while (gen == sGeneration && System.currentTimeMillis() < deadline) {
                    if (ts.isClosed()) {
                        break;
                    }
                    if (isListeningViaShell(app, RELAY_PORT)) {
                        ready = true;
                        break;
                    }
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (gen != sGeneration) {
                    break;
                }
                if (ready) {
                    sListenerReady = true;
                    sLastError = "";
                    Log.i(TAG, "relay ready listen=0.0.0.0:" + RELAY_PORT
                            + " -> 127.0.0.1:" + targetPort + " (gen=" + gen + ")");
                    /* drain shell stdout（脚本本身不输出，错误也已丢弃），直到流关闭 */
                    InputStream in = ts.getInputStream();
                    byte[] buf = new byte[2048];
                    while (gen == sGeneration) {
                        try {
                            int n = in.read(buf);
                            if (n < 0) {
                                break;
                            }
                        } catch (SocketTimeoutException ste) {
                            if (ts.isClosed()) {
                                break;
                            }
                        } catch (IOException ioe) {
                            break;
                        }
                    }
                    if (gen == sGeneration) {
                        sLastError = "中继 shell 流已断开，自动重连";
                        Log.w(TAG, "relay shell stream closed gen=" + gen + "，准备重连");
                    }
                } else {
                    sLastError = ts.isClosed() ? "中继 shell 流已关闭"
                            : ("shell 监听 " + RELAY_PORT + " 未就绪");
                    Log.w(TAG, "relay not ready gen=" + gen + ": " + sLastError + "，关闭流重试");
                }
            } catch (Throwable t) {
                sLastError = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
                Log.w(TAG, "relay loop error gen=" + gen + ": " + sLastError);
            } finally {
                if (gen == sGeneration) {
                    sListenerReady = false;
                }
                if (ts != null) {
                    synchronized (LOCK) {
                        if (sStream == ts) {
                            sStream = null;
                        }
                    }
                    try {
                        ts.close();
                    } catch (Throwable ignore) {
                    }
                }
            }
            if (gen != sGeneration || !isEnabled(app)) {
                break;
            }
            try {
                Thread.sleep(700L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        synchronized (LOCK) {
            if (gen == sGeneration) {
                sRunning = false;
                sListenerReady = false;
                closeStreamLocked();
            }
        }
    }

    /** 把 relay 脚本写进车机 /data/local/tmp/p7srrelay.sh（shell 身份；base64 避免多行/引号问题）。 */
    private static boolean deployScript(Context app) throws IOException {
        byte[] raw = SCRIPT.getBytes(StandardCharsets.UTF_8);
        String b64 = Base64.encodeToString(raw, Base64.NO_WRAP);
        String cmd = "sh -c 'echo " + b64 + " | toybox base64 -d > " + REMOTE_SCRIPT
                + "; chmod 755 " + REMOTE_SCRIPT + "; wc -c < " + REMOTE_SCRIPT + "'";
        String out = execQuick(app, cmd, 5000L);
        boolean ok = out != null && out.contains(String.valueOf(raw.length));
        Log.i(TAG, "deployScript bytes=" + raw.length + " ok=" + ok + " out=["
                + (out == null ? "" : out.replace('\n', ' ').trim()) + "]");
        return ok;
    }

    /** 通过 ADB shell 执行一次性命令并读回 stdout（用于写脚本/停止脚本）。 */
    private static String execQuick(Context app, String shellCmd, long timeoutMs) throws IOException {
        AdbTunnel.TunnelStream ts = AdbTunnel.openShellStream(app, shellCmd, 6000);
        try {
            ts.setReadTimeout(1000);
            InputStream in = ts.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                try {
                    int n = in.read(buf);
                    if (n < 0) {
                        break;
                    }
                    if (n > 0) {
                        bos.write(buf, 0, n);
                    }
                    if (ts.isClosed()) {
                        break;
                    }
                } catch (SocketTimeoutException ste) {
                    if (ts.isClosed()) {
                        break;
                    }
                }
            }
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                ts.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /**
     * beta42 r2：非侵入式就绪检查——经 ADB shell 读 /proc/net/tcp{,6}，判断端口是否处于 LISTEN(0A)。
     * 不向 7003 发起连接，因此不会消费连接/打断中继监听；失败只返回 false 由调用方重试。
     */
    private static boolean isListeningViaShell(Context app, int port) {
        try {
            String out = execQuick(app, "cat /proc/net/tcp /proc/net/tcp6", 1800L);
            return procHasListen(out, port);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean procHasListen(String dump, int port) {
        if (dump == null || dump.length() == 0) {
            return false;
        }
        String hex = Integer.toHexString(port).toUpperCase();
        while (hex.length() < 4) {
            hex = "0" + hex;
        }
        String[] lines = dump.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String[] p = lines[i].trim().split("\\s+");
            if (p.length < 4) {
                continue;
            }
            if (p[1].toUpperCase().endsWith(":" + hex) && "0A".equalsIgnoreCase(p[3])) {
                return true;
            }
        }
        return false;
    }
}
