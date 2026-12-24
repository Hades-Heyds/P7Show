package com.show.p7;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * SR 帧接收服务。
 *
 * 依据《P7show_7000接收端改造与部署技术文档_20261121.md》§4.1 / §4.3 / §5.3 重写：
 *
 * 1) accept / read 循环（§4.1）
 *    - 用 BufferedReader.readLine() 行式读取，绝不定长读；
 *    - 一次 accept 内持续读到 EOF（仪表每 100 帧约 22 s 主动断开，EOF 是正常行为）；
 *    - 单连接内的任何异常只影响该连接，外层 accept 循环必须继续；
 *    - ServerSocket 在 Service 生命周期内只创建一次（重复 new 会 bind 失败），
 *      开启 SO_REUSEADDR 避免重连端口占用；
 *    - 无帧监控触发的重建，只关闭旧 socket 后由 accept 线程自行重建，
 *      **不在监控线程内阻塞**。
 *
 * 2) 帧状态与无帧监控（§4.3）
 *    - 每收一帧更新 lastFrameAt / frameCount；
 *    - 每 15 s 巡检一次，now - lastFrameAt > 30 s 打 WARN 并重建 ServerSocket；
 *    - 每 60 s 打一条心跳 frames=N fps=X idle=..s conns=.. lastT=..。
 *
 * 3) 帧出口保持不变：静态 FrameSink.onSrFrame，由 SrBridge 注入后推给
 *    window.__SR.ingest（JS 入口不变）。
 */
public class SrReceiverService extends Service {

    public static final String TAG = "SrReceiver";
    /** 默认监听端口（v2.3.0beta10 起实际端口以配置项 sr_cfg_recv_port 为准，默认仍为 7000） */
    public static final int PORT = 7000;
    /** 自动探测端口列表（对齐 SRViewer SrTcpReceiver.PORTS）：配置端口 bind 失败按序回退。 */
    private static final int[] PORT_CANDIDATES = {7000, 7001, 7002};
    private static final int BACKLOG = 4;
    /** 帧新鲜阈值：最近一帧距今 &lt; 6000ms（对齐 SRViewer frameAgeMs/waitForFrames）。 */
    public static final long FRAME_FRESH_MS = 6000L;
    public static final int NOTIFY_ID = 7101;
    private static final String CHANNEL_ID = "sr_receiver";

    /** 当前实际监听端口（bind 成功后更新；可能是配置端口或回退到的 7000/7001/7002） */
    private static volatile int sListenPort = PORT;
    /** 配置期望端口（SrChejiDeployer.cfgRecvPort）；用于判断配置变化是否需要重绑 */
    private static volatile int sWantPort = PORT;
    /** 服务实例引用：配置变更时用于关旧监听、让 accept 线程按新端口重绑 */
    private static volatile SrReceiverService sInst;

    public static int listenPort() {
        return sListenPort;
    }

    /**
     * v2.3.0beta33：车机接收端<b>真实 bind 成功</b>的端口；服务未运行或尚未 bind 返回 0。
     *
     * <p>与 {@link #listenPort()} 的区别：{@code listenPort()} 在服务刚创建、bind 尚未完成时
     * 会先返回配置期望端口（onCreate 中的 {@code sListenPort = sWantPort}）。部署器写仪表
     * {@code /data/sr/port} 必须用本方法，避免把配置端口写进仪表、实际却监听在回退端口
     * （7000 被占时退到 7001/7002），导致 srfwd 连错端口。</p>
     */
    public static int boundPort() {
        SrReceiverService inst = sInst;
        if (inst == null || !sRunning) {
            return 0;
        }
        ServerSocket s = inst.server;
        if (s == null || s.isClosed() || !s.isBound()) {
            return 0;
        }
        try {
            int p = s.getLocalPort();
            return (p > 0 && p < 65536) ? p : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 取数帧端口配置变更通知：若服务在跑且配置端口变化，关闭旧监听 socket，
     * accept 线程下一轮 ensureServer() 会按新配置端口重新探测绑定。
     */
    public static void onRecvPortChanged() {
        SrReceiverService inst = sInst;
        if (inst == null || !sRunning) {
            return;
        }
        try {
            int want = SrChejiDeployer.cfgRecvPort(inst);
            if (want != sWantPort) {
                Log.i(TAG, "recv port changed " + sWantPort + " -> " + want + ", rebinding");
                inst.rebuildServer();
            }
        } catch (Throwable t) {
            Log.w(TAG, "onRecvPortChanged failed: " + t);
        }
    }

    private static volatile int sBindFailCount = 0;   // v2.2.6-beta14：bind 连续失败次数（退避重试用）
    private static volatile long sStartAtMs = 0L;      // v2.2.6-beta14：本轮启动时刻，健康检查启动宽限期（避免刚 bind 就被判定不健康而重建）
    // v2.2.6-beta17（A 方案 P0）：FRAME_LINES 常量已删除。
    // 帧边界只认「T= 起帧 + 下一 T= 收帧」这一条规则；行数上限只作异常保护，见 SrFrameParser.MAX_FRAME_LINES（64）。
    // 因此 v3 的 24 行、v4 的 34 行、以及后续新增段的更多行都能直接消费，不需要再改本类。
    /** beta17（P5）：最近一条连接的解析汇总（未知 key / 缺段 / 溢出），由 statusJson 透出 */
    private static volatile String sParserStats = "";
    /** 无帧巡检周期（文档 §4.3） */
    public static final long CHECK_PERIOD_MS = 15000L;
    /** 无帧告警 + 重建阈值（文档 §4.3） */
    public static final long NO_FRAME_THRESHOLD_MS = 30000L;
    /** 心跳统计周期（文档 §4.3） */
    public static final long HEARTBEAT_PERIOD_MS = 60000L;
    /** 重建节流：避免无帧状态下每 15 s 反复 close/bind 抖动 */
    private static final long REBUILD_MIN_GAP_MS = 30000L;
    /** bind 失败后的退避 */
    private static final long BIND_RETRY_GAP_MS = 2000L;
    /** 单连接结束后的短暂停顿（仪表 1 s 后重连，不得长睡） */
    private static final long CONN_GAP_MS = 200L;

    /** 收到帧的回调（由 SrBridge 注册，负责注入 WebView 的 window.__SR.ingest） */
    public interface FrameSink {
        void onSrFrame(SrFrame frame);
    }

    private static volatile FrameSink sSink;

    /**
     * 小地图帧回调（v2.2.11-mmsr）。
     *
     * 仪表侧小地图改成与 SR 同一条链路后，"MMF &lt;len&gt;" + JPEG 也从本服务（7000）进来，
     * 由 MinimapBridge 注册本回调后推给 window.__MINIMAP.onFrame。
     * 与 FrameSink 完全分开：小地图断流绝不影响 SR 判定，SR 解析失败也绝不影响小地图。
     */
    public interface MinimapSink {
        void onMinimapFrame(byte[] jpeg, long atMs, String peer);
    }

    private static volatile MinimapSink sMmSink;

    public static void setMinimapSink(MinimapSink sink) {
        sMmSink = sink;
    }

    private static volatile SrFrame sLatest;
    private static volatile long sFrameCount = 0L;
    private static volatile long sLastFrameMs = 0L;
    private static volatile long sConnCount = 0L;
    private static volatile long sLineCount = 0L;
    private static volatile long sParseFail = 0L;
    private static volatile long sDiscardedLines = 0L;
    private static volatile long sRebuildCount = 0L;
    private static volatile String sLastError = "";
    private static volatile String sLastPeer = "";
    private static volatile boolean sRunning = false;

    // ---- v2.2.11-mmsr：小地图（MMF）链路统计，与 SR 统计完全隔离 ----
    private static volatile long sMmFrames = 0L;
    private static volatile long sMmLastFrameMs = 0L;
    private static volatile long sMmBytes = 0L;
    private static volatile long sMmBad = 0L;
    private static volatile long sMmSeq = 0L;
    private static volatile String sMmPeer = "";
    private static volatile String sMmLastError = "";
    /** 小地图帧合法长度区间（mmframe.sh 出 5 KB ~ 200 KB，这里放宽到 1 KB ~ 512 KB） */
    public static final int MM_MIN_BYTES = 1024;
    public static final int MM_MAX_BYTES = 512 * 1024;
    /** 读到 "MMF len" 之后必须在此时限内读完 len 字节 */
    private static final int MM_READ_TIMEOUT_MS = 3000;
    /** 单行长度保护：异常对端灌长行时丢弃，避免吃内存 */
    private static final int MM_MAX_LINE_BYTES = 8192;
    /** 在线连接（Service 停止时统一关闭，避免长连接泄漏） */
    private final java.util.List<Socket> conns =
            java.util.Collections.synchronizedList(new java.util.ArrayList<Socket>());

    /** 唯一监听实例：Service 生命周期内只创建一次（§4.1） */
    private volatile ServerSocket server;
    private volatile Thread acceptThread;
    private volatile Thread watchThread;
    /** 上次重建时间，用于节流 */
    private volatile long lastRebuildMs = 0L;
    /** 上次无帧告警时间，用于抑制刷屏（不篡改 lastFrameAt，保住 SrSelfHealer 判据） */
    private volatile long lastNoFrameWarnMs = 0L;

    // ===================================================================================
    // 静态访问（供桥接层查询状态 / 注册回调）
    // ===================================================================================

    public static void setSink(FrameSink sink) {
        sSink = sink;
    }

    public static SrFrame latest() {
        return sLatest;
    }

    public static long frameCount() {
        return sFrameCount;
    }

    public static long lastFrameMs() {
        return sLastFrameMs;
    }

    /** 最近一帧距今毫秒数；从未收到帧返回 {@link Long#MAX_VALUE}（对齐 SRViewer SrReceiverService）。 */
    public static long frameAgeMs() {
        long last = sLastFrameMs;
        /* sLastFrameMs 在服务启动时会先填当前时间（给无帧看门狗当基准，见 onStartCommand），
         * 因此必须同时要求确实收到过 SR 帧，否则会误把「刚启动还没收帧」判成新鲜帧。 */
        if (last <= 0L || sFrameCount <= 0L) {
            return Long.MAX_VALUE;
        }
        return System.currentTimeMillis() - last;
    }

    /**
     * 等待新鲜帧：每 500ms 轮询，{@link #frameAgeMs()} &lt; {@link #FRAME_FRESH_MS}（6000ms）即返回 true。
     * 对齐 SRViewer SrReceiverService.waitForFrames(long)。
     */
    public static boolean waitForFrames(long timeoutMs) {
        long t0 = System.currentTimeMillis();
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (frameAgeMs() < FRAME_FRESH_MS) {
                return true;
            }
            try {
                Thread.sleep(500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    public static boolean isRunning() {
        return sRunning;
    }

    // ---------------- 小地图（MMF）状态访问 ----------------

    public static long mmFrameCount() {
        return sMmFrames;
    }

    public static long mmLastFrameMs() {
        return sMmLastFrameMs;
    }

    public static long mmBytes() {
        return sMmBytes;
    }

    public static long mmBadCount() {
        return sMmBad;
    }

    public static String mmPeer() {
        return sMmPeer;
    }

    public static String mmLastError() {
        return sMmLastError;
    }

    /** SR 与 MMF 任一条链路的最近收帧时刻（无帧巡检用，链路只剩一条也不会误重建） */
    public static long lastAnyFrameMs() {
        long a = sLastFrameMs;
        long b = sMmLastFrameMs;
        return a > b ? a : b;
    }

    public static String lastError() {
        return sLastError;
    }

    public static String statusJson() {
        SrFrame f = sLatest;
        StringBuilder sb = new StringBuilder(320);
        sb.append('{');
        sb.append("\"running\":").append(sRunning).append(',');
        sb.append("\"port\":").append(sListenPort).append(',');
        sb.append("\"want_port\":").append(sWantPort).append(',');
        sb.append("\"frames\":").append(sFrameCount).append(',');
        sb.append("\"conns\":").append(sConnCount).append(',');
        sb.append("\"lines\":").append(sLineCount).append(',');
        sb.append("\"parse_fail\":").append(sParseFail).append(',');
        sb.append("\"drop_lines\":").append(sDiscardedLines).append(',');
        sb.append("\"parser\":\"").append(sParserStats.replace("\"", "'")).append("\",");
        sb.append("\"rebuilds\":").append(sRebuildCount).append(',');
        sb.append("\"last_frame_ms\":").append(sLastFrameMs).append(',');
        sb.append("\"no_frame_threshold_ms\":").append(NO_FRAME_THRESHOLD_MS).append(',');
        sb.append("\"peer\":\"").append(sLastPeer).append("\",");
        sb.append("\"error\":\"").append(sLastError.replace("\"", "'")).append("\",");
        sb.append("\"relay\":\"").append(SrShellRelay.statusText().replace("\"", "'")).append("\",");
        // v2.2.11-mmsr：小地图走同一条链路后的统计（mm_ 前缀，与 SR 字段区分）
        sb.append("\"mm_frames\":").append(sMmFrames).append(',');
        sb.append("\"mm_last_frame_ms\":").append(sMmLastFrameMs).append(',');
        sb.append("\"mm_bytes\":").append(sMmBytes).append(',');
        sb.append("\"mm_bad\":").append(sMmBad).append(',');
        sb.append("\"mm_peer\":\"").append(sMmPeer).append("\",");
        sb.append("\"mm_error\":\"").append(sMmLastError.replace("\"", "'")).append("\",");
        if (f == null) {
            sb.append("\"frame\":null");
        } else {
            sb.append("\"frame\":{");
            sb.append("\"T\":").append(f.timestamp).append(',');
            sb.append("\"gear\":").append(f.gear).append(',');
            sb.append("\"speed\":").append(f.speedKph).append(',');
            sb.append("\"limit\":").append(f.speedLimit).append(',');
            sb.append("\"targets\":").append(f.targets.size()).append(',');
            sb.append("\"lanes\":").append(f.lanes.size()).append(',');
            sb.append("\"valid\":").append(f.valid());
            sb.append('}');
        }
        sb.append('}');
        return sb.toString();
    }

    // ===================================================================================
    // 生命周期
    // ===================================================================================

    @Override
    public void onCreate() {
        super.onCreate();
        sInst = this;
        try {
            sWantPort = SrChejiDeployer.cfgRecvPort(this);
        } catch (Throwable t) {
            sWantPort = PORT;
        }
        if (!sRunning) {
            sListenPort = sWantPort;
        }
        ensureChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundCompat();
        // beta35：仅本次 onStartCommand 真正启动/重启了接收循环时才探活一次 CMD_STATUS。
        // 旧实现每次幂等 startForegroundService（P7App/SrBridge/openSR/SrWatchdog 启动期各发一次）
        // 都 sendOnce 一条 p7setup.sh u（仪表侧 ~8s/条 + 3s 间隔离散），把 30510 闸门堵满一分钟，
        // 主页按钮的 s1/mmlink u 拉起命令被排队几十秒。
        final boolean wasRunning = sRunning;
        try {
            SrRuntime.init(this);
        } catch (Throwable t) {
            Log.w(TAG, "SrRuntime.init failed: " + t);
        }
        /* v2.3.0beta10：监听端口跟随配置（默认 7000），与部署时写入仪表 /data/sr/port 的值同源；
         * v1.10.115 对齐：sWantPort 记配置期望端口，sListenPort 只记实际 bind 成功的端口（含回退）。 */
        int cfgWant = sWantPort;
        try {
            cfgWant = SrChejiDeployer.cfgRecvPort(this);
        } catch (Throwable t) {
            Log.w(TAG, "read recv port failed: " + t);
        }
        final boolean wantChanged = cfgWant != sWantPort;
        sWantPort = cfgWant;

        if (sRunning) {
            // 幂等：已运行时不重复建线程，但必须校验监听线程/看门狗/socket 是否真的存活并补拉。
            // v2.2.6-beta14 修复：进程重启或监听线程异常退出后，再次拉起被无条件忽略 → 永久收不到 SR。
            boolean acceptAlive = acceptThread != null && acceptThread.isAlive();
            boolean watchAlive = watchThread != null && watchThread.isAlive();
            ServerSocket cur = server;
            boolean listening = cur != null && cur.isBound() && !cur.isClosed();
            long sinceStart = sStartAtMs > 0 ? (System.currentTimeMillis() - sStartAtMs) : Long.MAX_VALUE;
            // 启动宽限 3s：accept 线程已在跑但 socket 尚未 bind 完成属正常初始化，不要误判并关掉刚建好的 socket
            if (acceptAlive && watchAlive && (listening || sinceStart < 3000L) && !wantChanged) {
                Log.i(TAG, "receiver already running, ignore start request (frames=" + sFrameCount + ")");
            } else {
                Log.w(TAG, "receiver running but unhealthy, re-arm (acceptAlive=" + acceptAlive
                        + " watchAlive=" + watchAlive + " listening=" + listening
                        + " wantChanged=" + wantChanged + ")");
                if (!listening || wantChanged) rebuildServer();
                startAcceptLoop();
                startWatchdog();
                sStartAtMs = System.currentTimeMillis();
            }
        } else {
            sRunning = true;
            if (sLastFrameMs <= 0L) sLastFrameMs = System.currentTimeMillis();
            startAcceptLoop();
            startWatchdog();
            sStartAtMs = System.currentTimeMillis();
            Log.i(TAG, "receiver started, want port=" + sWantPort);
        }

        // 服务（重）建时探活一次：覆盖"车机先起、仪表后断电重来"的场景。
        // v1.2 起不再走 SrSelfHealer，改为经 LinkSession 闸门下发唯一短命令 p7setup.sh u（只读复核）。
        if (!wasRunning) {
            Log.i(TAG, "receiver started (beta35 r8: 启动期不再发送 sr-service-probe，避免占用 30510 闸门)");
        }
        // START_STICKY：被系统回收后自动重建
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        if (sInst == this) sInst = null;
        closeServer();
        Thread at = acceptThread;
        acceptThread = null;
        if (at != null) at.interrupt();
        Thread wt = watchThread;
        watchThread = null;
        if (wt != null) wt.interrupt();
        try {
            SrShellRelay.stop(this);
        } catch (Throwable ignore) {
        }
        Log.i(TAG, "receiver stopped, total frames=" + sFrameCount);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ===================================================================================
    // accept 主循环（§4.1）
    // ===================================================================================

    private void startAcceptLoop() {
        if (acceptThread != null && acceptThread.isAlive()) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "sr-accept");
        t.setDaemon(true);
        acceptThread = t;
        t.start();
    }

    private void acceptLoop() {
        Log.i(TAG, "accept loop start");
        while (sRunning && !Thread.currentThread().isInterrupted()) {
            ServerSocket srv = ensureServer();
            if (srv == null) {
                sleepQuiet(BIND_RETRY_GAP_MS);
                continue;
            }
            Socket sock = null;
            try {
                sock = srv.accept();                 // 阻塞等仪表连入
                final Socket conn = sock;
                sConnCount = sConnCount + 1;
                final long no = sConnCount;
                final String peer = (conn.getInetAddress() == null)
                        ? "?" : conn.getInetAddress().getHostAddress();
                sLastPeer = peer;
                sLastError = "";
                conns.add(conn);
                Log.i(TAG, "conn#" + no + " accepted from " + peer);
                // v2.2.11-mmsr：一条连接一个处理线程。
                // SR 改成 PER=0 长连接后单条连接不再 EOF，串行 handleConnection 会把
                // 后续所有重连堵在 backlog 里（小地图那条也会一起饿死），这里必须并发。
                Thread th = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            handleConnection(conn, no, peer);
                        } catch (Throwable e) {
                            sLastError = e.getClass().getSimpleName() + ": "
                                    + (e.getMessage() == null ? "" : e.getMessage());
                            Log.w(TAG, "conn#" + no + " error: " + sLastError);
                        } finally {
                            conns.remove(conn);
                            closeQuietly(conn);
                            Log.i(TAG, "conn#" + no + " closed, sr=" + sFrameCount
                                    + " mm=" + sMmFrames);
                        }
                    }
                }, "sr-conn-" + no);
                th.setDaemon(true);
                th.start();
            } catch (Exception e) {
                // accept 层异常（含 server 被重建关闭导致的 SocketException）绝不允许终止外层循环
                sLastError = e.getClass().getSimpleName() + ": "
                        + (e.getMessage() == null ? "" : e.getMessage());
                Log.w(TAG, "accept error: " + sLastError);
                closeQuietly(sock);
                // 出错后短暂退避，避免空转
                sleepQuiet(CONN_GAP_MS);
            }
        }
        // Service 停止：把还在跑的长连接一起收掉
        synchronized (conns) {
            for (Socket s : conns.toArray(new Socket[0])) {
                closeQuietly(s);
            }
            conns.clear();
        }
        Log.i(TAG, "accept loop exit");
    }

    /** 保证监听实例唯一：已存在且未关闭则复用，重复 new 会 bind 失败（§4.1） */
    private ServerSocket ensureServer() {
        int want = sWantPort > 0 ? sWantPort : PORT;
        try {
            want = SrChejiDeployer.cfgRecvPort(this);
        } catch (Throwable ignore) {
        }
        ServerSocket cur = server;
        if (cur != null && !cur.isClosed() && cur.isBound()) {
            if (want == sWantPort) return cur;
            /* 端口配置已变更：关旧监听，本轮按新配置端口重新探测绑定（accept 线程会继续循环） */
            Log.i(TAG, "listen port changed " + sWantPort + " -> " + want + ", rebinding");
            closeServer();
        }
        synchronized (this) {
            cur = server;
            if (cur != null && !cur.isClosed() && cur.isBound()) return cur;
            /* v1.10.115 对齐 SrTcpReceiver.bind()：配置端口优先，失败按 7000/7001/7002 探测回退 */
            int[] candidates = buildPortCandidates(want);
            String lastErr = "";
            for (int p : candidates) {
                ServerSocket s = null;
                try {
                    s = new ServerSocket();
                    s.setReuseAddress(true);             // 避免重连时端口占用
                    s.bind(new InetSocketAddress(p), BACKLOG);
                    s.setSoTimeout(0);                   // 常驻等待
                    server = s;
                    sListenPort = p;
                    sWantPort = want;
                    sRunning = true;
                    sBindFailCount = 0;
                    Log.i(TAG, "listen on " + p + (p != want ? " (fallback, want " + want + ")" : ""));
                    /* bind 成功（含回退端口）后把仪表回连端口写回 /data/sr/port。
                     * beta42：启用 shell 中继时写中继监听端口 7003（先把中继起到把帧转给 127.0.0.1:p）；
                     * 中继不可用则回退写本机实际监听端口 p（仪表需能直连 App）。 */
                    int advertised = p;
                    try {
                        if (SrShellRelay.isEnabled(SrReceiverService.this)
                                && AdbTunnel.allowed(SrReceiverService.this)) {
                            /* beta42 r2：中继已启用就保持写 7003（即使当前还没就绪，后台持续重试；
                             * 回退写 p=7000 在 UID 拦截车上必然无帧，只会固化故障） */
                            advertised = SrShellRelay.RELAY_PORT;
                            if (SrShellRelay.ensureStarted(SrReceiverService.this, p)) {
                                Log.i(TAG, "shell relay active: meter -> car:" + advertised
                                        + " (shell) -> 127.0.0.1:" + p);
                            } else {
                                Log.w(TAG, "shell relay enabled but not ready yet: " + SrShellRelay.lastError()
                                        + ", keep RELAY_PORT " + advertised + " and retry in background");
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "shell relay ensure failed: " + t);
                    }
                    syncPortToMeter(advertised);
                    return s;
                } catch (Exception e) {
                    lastErr = e.getClass().getSimpleName() + ": "
                            + (e.getMessage() == null ? "" : e.getMessage());
                    closeQuietly(s);
                }
            }
            sLastError = lastErr;
            sBindFailCount++;
            // v2.2.6-beta14：端口占用/权限异常时按 2s→4s→8s→16s→30s 退避重试，既避免死循环刷日志也避免永不恢复
            long retryWait = Math.min(30000L, BIND_RETRY_GAP_MS << Math.min(4, sBindFailCount - 1));
            Log.e(TAG, "bind " + want + " failed(#" + sBindFailCount + ") tried " + candidates.length
                    + " ports: " + sLastError + ", retry in " + retryWait + "ms");
            sleepQuiet(retryWait);
            return null;
        }
    }

    /** 候选端口：配置端口优先，其后按 7000/7001/7002 顺序回退（去重）。 */
    private static int[] buildPortCandidates(int want) {
        int[] out = new int[1 + PORT_CANDIDATES.length];
        int n = 0;
        if (want > 0 && want < 65536) {
            out[n++] = want;
        }
        for (int p : PORT_CANDIDATES) {
            boolean dup = false;
            for (int i = 0; i < n; i++) {
                if (out[i] == p) {
                    dup = true;
                    break;
                }
            }
            if (!dup && n < out.length) {
                out[n++] = p;
            }
        }
        if (n == out.length) {
            return out;
        }
        int[] trim = new int[n];
        System.arraycopy(out, 0, trim, 0, n);
        return trim;
    }

    /** bind 成功后异步把实际监听端口写回仪表 /data/sr/port（纯数字无换行；失败只记日志，不阻断收帧）。 */
    private void syncPortToMeter(final int port) {
        final Context app = getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String host = SrChejiDeployer.cfgHost(app);
                    boolean ok = SrDeployer115.pushRecvPort(app, host, port);
                    Log.i(TAG, "sync meter port " + port + " -> " + host + " /data/sr/port "
                            + (ok ? "OK" : "failed")
                            + (SrShellRelay.isEnabled(getApplicationContext())
                            ? (" [relay=" + SrShellRelay.statusText() + "]") : ""));
                } catch (Throwable e) {
                    Log.w(TAG, "sync listen port " + port + " failed: " + e);
                }
            }
        }, "sr-port-sync");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 单连接处理：字节级按行读取，帧组装交给 SrFrameParser（§4.1 + §4.2）。
     *
     * v2.2.11-mmsr：7000 端口现在同时承载 SR 文本帧和小地图 JPEG。
     *  - 行首 "MMF &lt;len&gt;"：紧跟 len 字节原始 JPEG。必须按长度精确读字节，
     *    绝不能再用 readLine 读 —— JPEG 里出现 0a/0d 会把帧切碎（这是老链路的坑）。
     *    读满后校验长度、SOI(ff d8)、EOI(ff d9)，再交给 MinimapSink。
     *  - 其余行：仍走既有 SrFrameParser（'T=' 起帧规则不变，SR 行为不回退）。
     *  - '#' 开头：mmframe.sh 的诊断行（正常已重定向到日志，这里只作兜底丢弃）。
     * 本方法内的异常由连接线程的 catch 兜住，只影响当前连接。
     */
    private void handleConnection(Socket sock, long connNo, String peer) throws Exception {
        sock.setTcpNoDelay(true);
        InputStream in = new BufferedInputStream(sock.getInputStream(), 65536);
        SrFrameParser parser = new SrFrameParser();
        ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(128);
        try {
            while (sRunning && !Thread.currentThread().isInterrupted()) {
                int b = in.read();
                if (b < 0) break;                              // EOF 是正常行为
                if (b == '\n') {
                    String line = lineBuf.toString("UTF-8");
                    lineBuf.reset();
                    if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
                    handleLine(line, in, peer, parser);
                    continue;
                }
                lineBuf.write(b);
                if (lineBuf.size() > MM_MAX_LINE_BYTES) {       // 脏行保护
                    lineBuf.reset();
                    sDiscardedLines++;
                }
            }
            SrFrame tail = parser.flush();                     // 收尾结算最后一帧
            if (tail != null) publish(tail);
            sParseFail += parser.parseErrors();
            sDiscardedLines += parser.discardedLines();
            sParserStats = parser.statsLine();
            Log.i(TAG, "conn#" + connNo + " closed: " + sParserStats);
        } finally {
            closeQuietly(in);
        }
    }

    /** 一行数据的分发：MMF 起帧走小地图二进制通道，其余一律仍是 SR 文本帧 */
    private void handleLine(String line, InputStream in, String peer, SrFrameParser parser)
            throws Exception {
        if (line.isEmpty()) return;
        if (line.charAt(0) == '#') return;                       // 仪表诊断行
        sLineCount++;
        if (line.startsWith("MMF ")) {
            long len = parseDecimal(line.substring(4).trim(), -1L);
            if (len < MM_MIN_BYTES || len > MM_MAX_BYTES) {
                // 长度不合法说明流已错位，无法再按行恢复，直接断开让仪表重连
                sMmBad = sMmBad + 1;
                sMmLastError = "bad_len:" + line;
                throw new IllegalStateException("MMF bad len: " + line);
            }
            byte[] buf = new byte[(int) len];
            readFully(in, buf, MM_READ_TIMEOUT_MS);
            if (!looksLikeJpeg(buf)) {
                sMmBad = sMmBad + 1;
                sMmLastError = "bad_jpeg:" + len;
                Log.w(TAG, "MMF bad jpeg len=" + len + " from " + peer);
                return;
            }
            publishMinimap(buf, peer);
            return;
        }
        SrFrame f = parser.feed(line);
        if (f != null) publish(f);
    }

    /** 按长度精确读满 len 字节，超出时限视为链路故障 */
    private static void readFully(InputStream in, byte[] buf, int timeoutMs) throws Exception {
        int off = 0;
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) {
                throw new java.io.EOFException("MMF body truncated " + off + "/" + buf.length);
            }
            off += n;
            if (System.currentTimeMillis() > deadline) {
                throw new java.io.IOException("MMF body timeout " + off + "/" + buf.length);
            }
        }
    }

    /** JPEG 完整性判据：SOI(ff d8) 开头、EOI(ff d9) 结尾 */
    private static boolean looksLikeJpeg(byte[] b) {
        if (b == null || b.length < 4) return false;
        if ((b[0] & 0xFF) != 0xFF || (b[1] & 0xFF) != 0xD8) return false;
        int n = b.length;
        return ((b[n - 2] & 0xFF) == 0xFF) && ((b[n - 1] & 0xFF) == 0xD9);
    }

    /** 小地图帧出口：更新 mm_ 统计并交给 MinimapSink（与 SR 的 publish 互不干扰） */
    private void publishMinimap(byte[] jpeg, String peer) {
        long now = System.currentTimeMillis();
        sMmSeq = sMmSeq + 1;
        sMmFrames = sMmSeq;
        sMmLastFrameMs = now;
        sMmBytes = sMmBytes + jpeg.length;
        sMmPeer = peer == null ? "" : peer;
        sMmLastError = "";
        MinimapSink sink = sMmSink;
        if (sink != null) {
            try {
                sink.onMinimapFrame(jpeg, now, sMmPeer);
            } catch (Throwable t) {
                Log.w(TAG, "minimap sink error: " + t);
            }
        }
    }

    private static long parseDecimal(String s, long dft) {
        if (s == null || s.length() == 0) return dft;
        long v = 0L;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return dft;
            v = v * 10 + (c - '0');
            if (v > 4L * 1024 * 1024) return dft;
        }
        return v;
    }

    /** 帧出口：只在需要时打日志，绝不每帧 IO（§5.4 要点） */
    private void publish(SrFrame f) {
        sLatest = f;
        sFrameCount++;
        sLastFrameMs = System.currentTimeMillis();
        FrameSink sink = sSink;
        if (sink == null) return;
        try {
            sink.onSrFrame(f);
        } catch (Throwable t) {
            Log.w(TAG, "dispatch fail: " + t);
        }
    }

    // ===================================================================================
    // 无帧监控（§4.3）
    // ===================================================================================

    private void startWatchdog() {
        if (watchThread != null && watchThread.isAlive()) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long lastBeatMs = System.currentTimeMillis();
                long framesAtBeat = sFrameCount;
                while (sRunning && !Thread.currentThread().isInterrupted()) {
                    sleepQuiet(CHECK_PERIOD_MS);
                    if (!sRunning) break;
                    long now = System.currentTimeMillis();
                    long idle = now - lastAnyFrameMs();
                    if (lastAnyFrameMs() > 0L && idle > NO_FRAME_THRESHOLD_MS) {
                        if (now - lastNoFrameWarnMs >= REBUILD_MIN_GAP_MS) {
                            lastNoFrameWarnMs = now;
                            Log.w(TAG, "NO FRAME for " + (idle / 1000) + "s (frames="
                                    + sFrameCount + " conns=" + sConnCount
                                    + "), rebuilding server");
                            rebuildServer();
                        }
                    }
                    /* beta42：shell 中继已启用但线程/监听掉了（如 ADB 授权晚到、adbd 重连）时补拉；
                     * 起来后把 /data/sr/port 写回 7003（失败只记日志，下一轮再试）。
                     * 另：中继就绪但从未收到帧（如部署时中继就绪晚于 port 写入）时，补写一次 7003，
                     * 让仪表 srfwd 下一轮重连拨到 shell 监听端口。 */
                    try {
                        if (SrShellRelay.isEnabled(SrReceiverService.this)
                                && AdbTunnel.allowed(SrReceiverService.this)) {
                            int bp = boundPort();
                            if (!SrShellRelay.isRunning()) {
                                if (bp > 0 && SrShellRelay.ensureStarted(SrReceiverService.this, bp)) {
                                    Log.i(TAG, "shell relay recovered: " + SrShellRelay.statusText());
                                    syncPortToMeter(SrShellRelay.RELAY_PORT);
                                }
                            } else if (sFrameCount == 0L && bp > 0
                                    && SrShellRelay.targetPort() == bp
                                    && now - lastNoFrameWarnMs >= REBUILD_MIN_GAP_MS) {
                                Log.i(TAG, "shell relay ready but no frames yet, re-sync port "
                                        + SrShellRelay.RELAY_PORT + ": " + SrShellRelay.statusText());
                                syncPortToMeter(SrShellRelay.RELAY_PORT);
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "shell relay retry failed: " + t);
                    }
                    if (now - lastBeatMs >= HEARTBEAT_PERIOD_MS) {
                        long span = now - lastBeatMs;
                        long delta = sFrameCount - framesAtBeat;
                        double fps = span > 0 ? (delta * 1000.0 / span) : 0.0;
                        lastBeatMs = now;
                        framesAtBeat = sFrameCount;
                        SrFrame f = sLatest;
                        Log.i(TAG, "hb frames=" + sFrameCount
                                + " fps=" + String.format(java.util.Locale.US, "%.2f", fps)
                                + " idle=" + (idle / 1000) + "s"
                                + " conns=" + sConnCount
                                + " lastT=" + (f == null ? "-" : String.valueOf(f.timestamp)));
                    }
                    // v1.2 起自愈链路下线：仪表侧保活由 p7setup.sh 自身的 pidfile 判活承担，
                    // 车机侧只做无帧计数与日志，不再触发任何 30510 长命令或直连 RPC。
                    Log.i(TAG, "frame watchdog tick (heal disabled by design)");
                }
                Log.i(TAG, "watchdog exit");
            }
        }, "sr-watch");
        t.setDaemon(true);
        watchThread = t;
        t.start();
        Log.i(TAG, "无帧监控已启动（周期 " + CHECK_PERIOD_MS + " ms，阈值 "
                + NO_FRAME_THRESHOLD_MS + " ms，心跳 " + HEARTBEAT_PERIOD_MS + " ms）");
    }

    /**
     * 重建监听 socket（§4.3 / §5.3 实现注意）：
     * 只关闭旧 socket 让其上的 accept 抛异常退出，由 accept 线程在下一轮 ensureServer() 内自行重建；
     * 若 accept 线程已不在，则另起线程重建。**绝不在监控线程内跑 acceptLoop**。
     */
    private void rebuildServer() {
        closeServer();
        sRebuildCount++;
        if (acceptThread == null || !acceptThread.isAlive()) {
            startAcceptLoop();
        }
    }

    private void closeServer() {
        ServerSocket s;
        synchronized (this) {
            s = server;
            server = null;
        }
        closeQuietly(s);
    }

    // ===================================================================================
    // 工具方法
    // ===================================================================================

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Exception ignore) {
        }
    }

    private static void closeQuietly(ServerSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Exception ignore) {
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (Exception ignore) {
        }
    }

    // ===================================================================================
    // 前台通知
    // ===================================================================================

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "SR 数据接收", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("SR 数据通道");
        b.setContentText("监听 " + sListenPort + "，等待仪表推流");
        b.setSmallIcon(android.R.drawable.stat_sys_download_done);
        b.setOngoing(true);
        b.setShowWhen(false);
        try {
            Intent it = new Intent(this, MainActivity.class);
            it.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, it,
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                            ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                            : PendingIntent.FLAG_UPDATE_CURRENT);
            b.setContentIntent(pi);
        } catch (Throwable ignore) {
        }
        return b.build();
    }

    private void startForegroundCompat() {
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFY_ID, n);
            }
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed: " + t);
        }
    }
}
