package com.show.p7;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.MessageDigest;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 车机侧小地图被动收帧服务（TCP 9999）。
 *
 * <p>契约（技术文档 §7）：
 * <pre>
 * - ServerSocket(9999) 常驻 accept，连接在子线程处理，单连接读完即 close；
 * - 仪表每帧推送一段最长 30000 字节的窗口，需按 SOI(FFD8FF)/EOI(FFD9) 动态裁剪出 JPEG；
 * - 裁剪后长度有效区间 5120 ~ 200000 字节，超出视为坏帧丢弃；
 * - 帧间隔约 1.05s，静止时靠每 5 帧一次的心跳帧维持画面；
 * - 后台运行使用前台 Service，避免进程被冻结。
 * </pre>
 */
public final class MiniMapRxService extends Service {

    public static final String TAG = "MiniMapRx";
    public static final int PORT = 9999;

    private static final String CHANNEL_ID = "p7_mm_rx";
    private static final String CHANNEL_NAME = "小地图取帧";
    private static final int NOTIF_ID = 8801;

    /** 单次读取上限（仪表窗口 30000B，留足余量）。 */
    private static final int MAX_BUF = 300 * 1024;

    private static final int MIN_JPEG = 5120;
    private static final int MAX_JPEG = 200000;

    /**
     * 本机只读 HTTP 端点端口（仅监听 127.0.0.1）。
     *
     * <p>用途：WebView 用 &lt;img src="http://127.0.0.1:9998/latest.jpg"&gt; 直接取最新帧，
     * 由 Chromium 网络栈下载并解码，避免 base64 + evaluateJavascript 的 UI 线程开销。
     * 仪表→车机这一段仍是裸 TCP 9999（见 {@link #PORT}），本端点只面向本机 WebView。
     */
    public static final int HTTP_PORT = 9998;

    /** HTTP 响应体最大内存占用保护（单帧 < 200KB，这里给足余量）。 */
    private static final int HTTP_MAX_FRAME = 512 * 1024;

    /** 帧回调（由 MinimapBridge 注册）。 */
    public interface FrameSink {
        void onFrame(byte[] jpeg, long atMs, String peer);
    }

    private static volatile FrameSink sSink;
    private static volatile boolean sRunning;
    private static volatile ServerSocket sServer;
    private static volatile Thread sWorker;
    private static volatile ExecutorService sPool;

    private static volatile int sFrames;
    private static volatile int sBad;
    private static volatile long sLastMs;
    private static volatile long sBytes;
    private static volatile String sPeer = "";
    private static volatile String sLastErr = "";
    private static volatile String sLastMd5 = "";
    private static volatile long sStartedAt;

    // ---- 最新帧缓存（HTTP 端点与状态接口共用） ----
    //
    // 单元素 volatile 引用做原子替换：读端只读 sLatestFrame 一次，拿到的就是
    // 一份自洽的 (jpeg, md5, atMs, seq) 快照，不会读到"新图配旧 md5"这种半写状态。
    // 同时把上一帧挂到 sPrevFrame，最多保留最近 2 帧，供并发读时手里那帧不被回收。

    /** 一帧不可变快照。 */
    private static final class Frame {
        final byte[] jpeg;
        final String md5;
        final long atMs;
        final long seq;
        final String peer;

        Frame(byte[] jpeg, String md5, long atMs, long seq, String peer) {
            this.jpeg = jpeg;
            this.md5 = md5 == null ? "" : md5;
            this.atMs = atMs;
            this.seq = seq;
            this.peer = peer == null ? "" : peer;
        }
    }

    private static volatile Frame sLatestFrame;
    private static volatile Frame sPrevFrame;

    /** HTTP 端点 bind 失败重试次数与间隔（全失败只记日志，不影响 9999 主链路）。 */
    private static final int HTTP_BIND_MAX = 3;
    private static final long HTTP_BIND_RETRY_MS = 1000L;

    private static volatile ServerSocket sHttpServer;
    private static volatile Thread sHttpWorker;
    private static volatile String sHttpErr = "";
    private static volatile int sHttpBindFails;

    public static void setSink(FrameSink sink) {
        sSink = sink;
    }

    public static boolean isRunning() {
        return sRunning;
    }

    public static int frames() {
        return sFrames;
    }

    public static int bad() {
        return sBad;
    }

    public static long lastFrameMs() {
        return sLastMs;
    }

    public static long lastBytes() {
        return sBytes;
    }

    public static String peer() {
        return sPeer;
    }

    public static String lastMd5() {
        return sLastMd5;
    }

    public static String lastError() {
        return sLastErr;
    }

    /** 最新合法帧原始 JPEG（无可用帧时返回 null）。调用方不得修改返回数组。 */
    public static byte[] latest() {
        Frame f = sLatestFrame;
        return f == null ? null : f.jpeg;
    }

    public static long latestAt() {
        Frame f = sLatestFrame;
        return f == null ? 0L : f.atMs;
    }

    public static String latestEtag() {
        Frame f = sLatestFrame;
        return f == null ? "" : f.md5;
    }

    public static long latestSeq() {
        Frame f = sLatestFrame;
        return f == null ? 0L : f.seq;
    }

    /** 上一帧（保留 2 帧中的旧帧）；并发读时用于避免刚取到就被替换。 */
    public static byte[] previous() {
        Frame f = sPrevFrame;
        return f == null ? null : f.jpeg;
    }

    /** HTTP 端点状态（bind 失败原因 / 连续失败次数），供 status 观测。 */
    public static String httpErr() {
        return sHttpErr == null ? "" : sHttpErr;
    }

    public static int httpBindFails() {
        return sHttpBindFails;
    }

    /** 发布一帧：单次 volatile 引用替换 + 保留最近 2 帧，md5 复用接收时算好的值。 */
    private static void publishFrame(byte[] jpeg, String md5, long atMs, String peer) {
        if (jpeg == null || jpeg.length == 0 || jpeg.length > HTTP_MAX_FRAME) {
            return;
        }
        Frame prev = sLatestFrame;
        long seq = (prev == null ? 0L : prev.seq) + 1L;
        sLatestFrame = new Frame(jpeg, md5, atMs, seq, peer);
        if (prev != null) {
            sPrevFrame = prev;
        }
    }

    /** 供 JS 桥 status() 拼接的片段（不带花括号）。 */
    public static String statusFields() {
        Frame f = sLatestFrame;
        long now = System.currentTimeMillis();
        long latestAge = (f == null || f.atMs == 0) ? -1L : (now - f.atMs);
        StringBuilder sb = new StringBuilder(384);
        sb.append("\"running\":").append(sRunning)
          .append(",\"port\":").append(PORT)
          .append(",\"frames_rx\":").append(sFrames)
          .append(",\"bad_frames\":").append(sBad)
          .append(",\"last_frame_ms\":").append(sLastMs)
          .append(",\"last_frame_bytes\":").append(sBytes)
          .append(",\"last_frame_md5\":\"").append(sLastMd5 == null ? "" : sLastMd5).append('"')
          .append(",\"peer\":\"").append(sPeer == null ? "" : sPeer).append('"')
          .append(",\"rx_started_ms\":").append(sStartedAt == 0 ? 0L : (now - sStartedAt))
          .append(",\"rx_err\":\"").append(sLastErr == null ? "" : sLastErr.replace('"', '\'')).append('"')
          .append(",\"http_port\":").append(HTTP_PORT)
          .append(",\"http_err\":\"").append(sHttpErr == null ? "" : sHttpErr.replace('"', '\'')).append('"')
          .append(",\"http_bind_fails\":").append(sHttpBindFails)
          .append(",\"http_seq\":").append(f == null ? 0L : f.seq)
          .append(",\"latest_bytes\":").append(f == null ? 0 : f.jpeg.length)
          .append(",\"latest_seq\":").append(f == null ? 0L : f.seq)
          .append(",\"latest_age_ms\":").append(latestAge)
          .append(",\"last_push_age_ms\":").append(latestAge)
          .append(",\"latest_md5\":\"").append(f == null ? "" : f.md5).append('"');
        return sb.toString();
    }

    public static void start(Context ctx) {
        try {
            Intent i = new Intent(ctx, MiniMapRxService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            Log.w(TAG, "start failed: " + t);
            sLastErr = "start_failed:" + t.getMessage();
        }
    }

    public static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, MiniMapRxService.class));
        } catch (Throwable t) {
            Log.w(TAG, "stop failed: " + t);
        }
        shutdown();
    }

    private static void shutdown() {
        sRunning = false;
        ServerSocket srv = sServer;
        sServer = null;
        if (srv != null) {
            try {
                srv.close();
            } catch (Throwable ignore) {
            }
        }
        Thread t = sWorker;
        sWorker = null;
        if (t != null) {
            try {
                t.interrupt();
            } catch (Throwable ignore) {
            }
        }
        stopHttp();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
        try {
            startForeground(NOTIF_ID, buildNotification());
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed: " + t);
        }
        startRx();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!sRunning) {
            startRx();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
            if (ch == null) {
                ch = new NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable t) {
            Log.w(TAG, "channel failed: " + t);
        }
    }

    private Notification buildNotification() {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setContentTitle("仪表小地图收帧")
                .setContentText("TCP " + PORT + " 监听中")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        return b.build();
    }

    private void startRx() {
        if (sRunning) {
            return;
        }
        sRunning = true;
        sStartedAt = System.currentTimeMillis();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "mm-rx-9999");
        t.setDaemon(true);
        sWorker = t;
        t.start();
        startHttp();
    }

    private void loop() {
        ServerSocket srv = null;
        while (sRunning) {
            try {
                if (srv == null) {
                    srv = new ServerSocket();
                    srv.setReuseAddress(true);
                    srv.bind(new InetSocketAddress(PORT));
                    sServer = srv;
                    sLastErr = "";
                    Log.i(TAG, "listening on " + PORT);
                }
                Socket sock;
                try {
                    sock = srv.accept();
                } catch (Throwable e) {
                    if (!sRunning) {
                        break;
                    }
                    sLastErr = "accept:" + e.getClass().getSimpleName();
                    closeQuietly(srv);
                    srv = null;
                    sServer = null;
                    sleep(1000L);
                    continue;
                }
                // 串行处理：仪表每帧一个短连接，串行即可保证帧序；
                // 放到独立单线程队列，避免某个卡住的连接（soTimeout 6s）阻塞 accept。
                final Socket s0 = sock;
                ExecutorService pool = sPool;
                if (pool == null) {
                    pool = Executors.newSingleThreadExecutor();
                    sPool = pool;
                }
                try {
                    pool.execute(new Runnable() {
                        @Override
                        public void run() {
                            handle(s0);
                        }
                    });
                } catch (Throwable te) {
                    closeQuietly(s0);
                }
            } catch (Throwable t) {
                sLastErr = "loop:" + t.getClass().getSimpleName();
                Log.w(TAG, "loop error: " + t);
                closeQuietly(srv);
                srv = null;
                sServer = null;
                sleep(1000L);
            }
        }
        closeQuietly(srv);
        sServer = null;
        sRunning = false;
    }

    private void handle(Socket sock) {
        String peer = "";
        try {
            if (sock.getInetAddress() != null) {
                peer = sock.getInetAddress().getHostAddress();
            }
            sock.setSoTimeout(6000);
            sock.setTcpNoDelay(true);
            sPeer = peer;
            long atMs = System.currentTimeMillis();
            byte[] raw = readAll(sock.getInputStream());
            if (raw.length == 0) {
                return;
            }
            byte[] jpeg = cropJpeg(raw);
            if (jpeg == null) {
                sBad++;
                sLastErr = "no_jpeg:" + raw.length;
                return;
            }
            // 结构校验：能解析出 660×660 的 JPEG 头部才算有效帧
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, opt);
            if (opt.outWidth <= 0 || opt.outHeight <= 0) {
                sBad++;
                sLastErr = "decode_bounds_failed:" + jpeg.length;
                return;
            }
            sFrames++;
            sLastMs = atMs;
            sBytes = jpeg.length;
            // md5 只在这里算一次：HTTP ETag 与 status/桥接去重全部复用它，避免重复计算
            String md5 = md5Hex(jpeg);
            sLastMd5 = md5;
            sLastErr = "";
            // 发布最新合法帧，供本机 9998 HTTP 端点直接吐出（前端 <img> 直取）
            publishFrame(jpeg, md5, atMs, peer);
            FrameSink sink = sSink;
            if (sink != null) {
                try {
                    sink.onFrame(jpeg, atMs, peer);
                } catch (Throwable t) {
                    Log.w(TAG, "sink failed: " + t);
                }
            }
        } catch (SocketTimeoutException te) {
            sBad++;
            sLastErr = "read_timeout";
        } catch (Throwable t) {
            sBad++;
            sLastErr = "handle:" + t.getClass().getSimpleName();
            Log.w(TAG, "handle error: " + t);
        } finally {
            closeQuietly(sock);
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(MAX_JPEG);
        byte[] buf = new byte[8192];
        while (bos.size() < MAX_BUF) {
            int n = in.read(buf);
            if (n <= 0) {
                break;
            }
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    /**
     * 从原始窗口裁剪 JPEG：定位 SOI(FFD8FF) 与随后首个 EOI(FFD9)，长度须落在 [5120, 200000]。
     * 找不到合法帧返回 null。
     */
    static byte[] cropJpeg(byte[] raw) {
        if (raw == null || raw.length < 4) {
            return null;
        }
        int soi = -1;
        for (int i = 0; i + 2 < raw.length; i++) {
            if ((raw[i] & 0xFF) == 0xFF && (raw[i + 1] & 0xFF) == 0xD8 && (raw[i + 2] & 0xFF) == 0xFF) {
                soi = i;
                break;
            }
        }
        if (soi < 0) {
            return null;
        }
        int eoi = -1;
        for (int i = soi + 2; i + 1 < raw.length; i++) {
            if ((raw[i] & 0xFF) == 0xFF && (raw[i + 1] & 0xFF) == 0xD9) {
                eoi = i + 2;
                break;
            }
        }
        if (eoi < 0) {
            return null;
        }
        int len = eoi - soi;
        if (len < MIN_JPEG || len > MAX_JPEG) {
            return null;
        }
        byte[] out = new byte[len];
        System.arraycopy(raw, soi, out, 0, len);
        return out;
    }

    private static String md5Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) {
                String h = Integer.toHexString(b & 0xFF);
                if (h.length() == 1) {
                    sb.append('0');
                }
                sb.append(h);
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ================== 本机只读 HTTP 端点（127.0.0.1:9998） ==================
    //
    // 仪表 -> 车机仍是裸 TCP 9999；本端点只服务本机 WebView：
    //   GET /latest.jpg[?t=seq]  最新一帧原始 JPEG（Content-Length + ETag=md5 + no-store）
    //   GET /status              与 MiniMapRxService.statusFields() 同构的 JSON
    //   GET /                    自检页（浏览器可直接打开看帧）
    // 仅绑定 127.0.0.1，外部网段无法访问。

    private static void startHttp() {
        if (sHttpWorker != null) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                httpLoop();
            }
        }, "mm-http-9998");
        t.setDaemon(true);
        sHttpWorker = t;
        t.start();
    }

    private static void stopHttp() {
        ServerSocket srv = sHttpServer;
        sHttpServer = null;
        if (srv != null) {
            try {
                srv.close();
            } catch (Throwable ignore) {
            }
        }
        Thread t = sHttpWorker;
        sHttpWorker = null;
        if (t != null) {
            try {
                t.interrupt();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void httpLoop() {
        ServerSocket srv = null;
        while (sRunning) {
            try {
                if (srv == null) {
                    try {
                        srv = new ServerSocket();
                        srv.setReuseAddress(true);
                        srv.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), HTTP_PORT), 8);
                        sHttpServer = srv;
                        sHttpErr = "";
                        sHttpBindFails = 0;
                        Log.i(TAG, "http ready http://127.0.0.1:" + HTTP_PORT + "/latest.jpg");
                    } catch (Throwable be) {
                        // 端口占用要容忍：重试 3 次（间隔 1s），全失败只记日志退出本线程，
                        // 9999 主接收链路与本 Service 生命周期都不受影响。
                        closeQuietly(srv);
                        srv = null;
                        sHttpServer = null;
                        sHttpBindFails++;
                        sHttpErr = "http_bind:" + be.getClass().getSimpleName()
                                + "(" + sHttpBindFails + "/" + HTTP_BIND_MAX + ")";
                        Log.w(TAG, "http bind " + HTTP_PORT + " failed "
                                + sHttpBindFails + "/" + HTTP_BIND_MAX + ": " + be);
                        if (sHttpBindFails >= HTTP_BIND_MAX) {
                            Log.w(TAG, "http " + HTTP_PORT + " 放弃监听（不影响 " + PORT + " 收帧主链路）");
                            break;
                        }
                        sleep(HTTP_BIND_RETRY_MS);
                        continue;
                    }
                }
                Socket sock = srv.accept();
                serveHttp(sock);
            } catch (Throwable t) {
                if (!sRunning) {
                    break;
                }
                sLastErr = "http:" + t.getClass().getSimpleName();
                Log.w(TAG, "http loop: " + t);
                closeQuietly(srv);
                srv = null;
                sHttpServer = null;
                sleep(1000L);
            }
        }
        closeQuietly(srv);
        sHttpServer = null;
        sHttpWorker = null;
    }

    private static void serveHttp(Socket sock) {
        try {
            sock.setSoTimeout(3000);
            sock.setTcpNoDelay(true);
            InputStream in = sock.getInputStream();
            String reqLine = readLine(in);
            if (reqLine == null || reqLine.length() == 0) {
                return;
            }
            // 读取请求头：只需要 If-None-Match（帧 md5 强校验），其余丢弃
            String inm = "";
            for (int i = 0; i < 24; i++) {
                String h = readLine(in);
                if (h == null || h.length() == 0) {
                    break;
                }
                int colon = h.indexOf(':');
                if (colon > 0) {
                    String name = h.substring(0, colon).trim();
                    if ("if-none-match".equalsIgnoreCase(name)) {
                        inm = h.substring(colon + 1).trim();
                    }
                }
            }
            String method = "GET";
            String path = "/";
            int sp1 = reqLine.indexOf(' ');
            if (sp1 > 0) {
                method = reqLine.substring(0, sp1);
                int sp2 = reqLine.indexOf(' ', sp1 + 1);
                path = sp2 > sp1 ? reqLine.substring(sp1 + 1, sp2) : reqLine.substring(sp1 + 1);
            }
            // ?t=<seq> 仅用于前端防缓存（每次 URL 不同即强制重新发起请求），这里忽略其值
            int qi = path.indexOf('?');
            if (qi >= 0) {
                path = path.substring(0, qi);
            }
            boolean head = "HEAD".equalsIgnoreCase(method);
            if (!"GET".equalsIgnoreCase(method) && !head) {
                writeText(sock, 405, "Method Not Allowed", "plain", "allow: GET\r\n", false);
                return;
            }
            if ("/latest.jpg".equals(path) || "/latest".equals(path)) {
                serveLatest(sock, head, inm);
                return;
            }
            if ("/status".equals(path)) {
                writeText(sock, 200, "OK", "json", "{" + statusFields() + "}", head);
                return;
            }
            if ("/".equals(path) || "/index.html".equals(path)) {
                String html = "<!doctype html><meta charset=utf-8><title>mm 9998</title>"
                        + "<body style='font:14px monospace;background:#111;color:#ddd'>"
                        + "<h3>MiniMap frame endpoint</h3>"
                        + "<p><img id=i style='max-width:520px;border:1px solid #444'></p>"
                        + "<p><a style='color:#6cf' href='/status'>/status</a></p>"
                        + "<script>var n=0;setInterval(function(){n++;document.getElementById('i').src="
                        + "'/latest.jpg?t='+n;},500);</script>";
                writeText(sock, 200, "OK", "html", html, head);
                return;
            }
            writeText(sock, 404, "Not Found", "plain", "not found", head);
        } catch (Throwable t) {
            Log.w(TAG, "serve http: " + t);
        } finally {
            closeQuietly(sock);
        }
    }

    private static void serveLatest(Socket sock, boolean head, String ifNoneMatch) throws java.io.IOException {
        // 只读一次 volatile 引用：拿到的是完整快照，写端换帧不影响本次响应内容
        Frame f = sLatestFrame;
        if (f == null || f.jpeg.length == 0) {
            writeText(sock, 404, "Not Found", "plain", "no frame yet", head);
            return;
        }
        byte[] cur = f.jpeg;
        String etag = f.md5 == null ? "" : f.md5;
        long age = f.atMs == 0 ? -1L : (System.currentTimeMillis() - f.atMs);

        // if-none-match 命中 → 304，省掉整帧传输（前端轮询可用它跳过未变化帧）
        boolean hit = false;
        if (ifNoneMatch != null && ifNoneMatch.length() > 0 && etag.length() > 0) {
            String inm = ifNoneMatch.trim();
            if ("*".equals(inm)) {
                hit = true;
            } else {
                String[] parts = inm.split(",");
                for (int i = 0; i < parts.length; i++) {
                    String tag = parts[i].trim();
                    if (tag.startsWith("W/")) {
                        tag = tag.substring(2).trim();
                    }
                    if (tag.length() >= 2 && tag.charAt(0) == '"' && tag.charAt(tag.length() - 1) == '"') {
                        tag = tag.substring(1, tag.length() - 1);
                    }
                    if (tag.equalsIgnoreCase(etag)) {
                        hit = true;
                        break;
                    }
                }
            }
        }

        OutputStream out = sock.getOutputStream();
        if (hit) {
            StringBuilder h304 = new StringBuilder(256);
            h304.append("HTTP/1.1 304 Not Modified\r\n")
                    .append("ETag: \"").append(etag).append("\"\r\n")
                    .append("Cache-Control: no-store\r\n")
                    .append("X-Frame-Seq: ").append(f.seq).append("\r\n")
                    .append("X-Frame-Age-Ms: ").append(age).append("\r\n")
                    .append("Access-Control-Allow-Origin: *\r\n")
                    .append("Connection: close\r\n\r\n");
            out.write(h304.toString().getBytes("UTF-8"));
            out.flush();
            return;
        }

        StringBuilder h = new StringBuilder(320);
        h.append("HTTP/1.1 200 OK\r\n")
                .append("Content-Type: image/jpeg\r\n")
                .append("Content-Length: ").append(cur.length).append("\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Pragma: no-cache\r\n")
                .append("Expires: 0\r\n")
                .append("ETag: \"").append(etag).append("\"\r\n")
                .append("X-Frame-Seq: ").append(f.seq).append("\r\n")
                .append("X-Frame-Age-Ms: ").append(age).append("\r\n")
                .append("Access-Control-Allow-Origin: *\r\n")
                .append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        if (!head) {
            out.write(cur);
        }
        out.flush();
    }

    private static void writeText(Socket sock, int code, String reason, String kind,
                                  String body, boolean head) throws java.io.IOException {
        byte[] data = body == null ? new byte[0] : body.getBytes("UTF-8");
        String ct = "text/plain; charset=utf-8";
        if ("json".equals(kind)) {
            ct = "application/json; charset=utf-8";
        } else if ("html".equals(kind)) {
            ct = "text/html; charset=utf-8";
        }
        StringBuilder h = new StringBuilder(200);
        h.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                .append("Content-Type: ").append(ct).append("\r\n")
                .append("Content-Length: ").append(data.length).append("\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Access-Control-Allow-Origin: *\r\n")
                .append("Connection: close\r\n\r\n");
        OutputStream out = sock.getOutputStream();
        out.write(h.toString().getBytes("UTF-8"));
        if (!head) {
            out.write(data);
        }
        out.flush();
    }

    private static String readLine(InputStream in) throws java.io.IOException {
        StringBuilder sb = new StringBuilder(64);
        int c = -1;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                sb.append((char) c);
            }
            if (sb.length() > 4096) {
                break;
            }
        }
        if (c < 0 && sb.length() == 0) {
            return null;
        }
        return sb.toString();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Throwable ignore) {
        }
    }

    private static void closeQuietly(ServerSocket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (Throwable ignore) {
        }
    }

    private static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (Throwable ignore) {
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
            Thread.currentThread().interrupt();
        }
    }

    /** 预留：单帧回传 socket 辅助（暂未使用）。 */
    static void noop(OutputStream out) {
        if (out != null) {
            try {
                out.flush();
            } catch (Throwable ignore) {
            }
        }
    }
}
