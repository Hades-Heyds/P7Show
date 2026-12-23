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

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 车机侧小地图<b>主动 HTTP 拉流</b>服务（beta19 新链路）。
 *
 * <p>链路（技术文档《P7Show 地图链路改造 · HTTP 拉流方案》§2）：
 * <pre>
 * 仪表 ECluster 共享内存 /dev/shm/carservice/ECluster
 *   → mmhttp5.sh 按 MMHTTP_IV 抓帧落盘 /data/p7assist/log/www/cur.jpg
 *   → 仪表 busybox httpd 监听 0.0.0.0:9999 静态提供 /cur.jpg
 *   → 【本类】车机侧 HttpURLConnection 主动 GET http://172.20.1.40:9999/cur.jpg
 *   → 三层帧校验 → 发布最新帧（本机 127.0.0.1:9998/latest.jpg 供 WebView &lt;img&gt; 直取）
 * </pre>
 *
 * <p>与旧链路的根本差别：旧链路是「车机 ServerSocket(9999) 被动接帧、仪表 nc 回推」，
 * 新链路<b>车机不监听任何对外端口</b>（9999 端口冲突会直接让 App 启动异常），
 * 改为车机主动拉取。因此本类不再有 accept 循环，{@code PORT} 的语义变为
 * 「仪表侧 HTTP 端口」。
 *
 * <p>取帧判据（文档 §4 三层校验，任一不通过即丢帧并计失败）：
 * <ol>
 *   <li>L1：HTTP 200 且 body 字节数 == Content-Length；</li>
 *   <li>L2：首 4 字节 FF D8 FF E0（完整 JFIF 头）、末 2 字节 FF D9；</li>
 *   <li>L3：1000 &lt; len &lt; 60000（帧长会浮动，绝不写死 15736）。</li>
 * </ol>
 *
 * <p>链路新鲜度：{@code age = Date 头 - Last-Modified 头}（同源时钟，免疫车机/仪表时钟偏差），
 * {@code age > 3000ms} 连续 3 次判 STALE；STALE 只做标记，<b>保留最后一帧不黑屏</b>。
 * Last-Modified 只有秒级精度，不能用来判断「有没有新帧」，新帧判定一律用帧内容 MD5。
 */
public final class MiniMapRxService extends Service {

    public static final String TAG = "MiniMapRx";

    /**
     * 仪表侧 HTTP 端口（beta57：仪表堆内取帧 mgrab.sh 默认监听 18080）。
     *
     * <p>v2.3.0beta35：仪表侧由 mgrab.sh v2.0 读取 /dev/shm/carservice/ECluster 环形缓冲最新帧，
     * 写入 www/frame.jpg，由 busybox httpd 持续监听 18080 提供标准 HTTP 静态响应；
     * 本类每 80ms 主动 GET /frame.jpg（短连接），按 Content-Length 读满并做结构校验。
     * 旧 nc 一连接一帧（无请求行）契约已随旧链路一并下线。</p>
     */
    public static final int PORT = 18080;

    /**
     * 取帧路径。mgrab.sh 对 {@code GET /} 与 {@code GET /frame.jpg} 等价，
     * 这里统一用显式路径，便于日志定位（文档 §4.3）。
     */
    public static final String FRAME_PATH = "/frame.jpg";

    /** 仪表 IP 默认值（172.20.1.40），可由 {@link #setRemote} 覆盖。 */
    public static final String DEFAULT_HOST = "172.20.1.40";

    private static final String CHANNEL_ID = "p7_mm_rx";
    private static final String CHANNEL_NAME = "小地图拉流";
    private static final int NOTIF_ID = 8801;

    /**
     * 合法单帧长度下界（beta31：2048）。
     *
     * <p>只做「明显不是一帧正常 JPEG」的下界拦截。**严禁把任何固定长度（如 10570 / 13440）
     * 作为合法判据**：仪表帧长随画面内容变化（无导航 10570B、挂导航 13440B），
     * 按固定长度卡会导致挂导航后永远收不到帧。
     */
    public static final int MIN_JPEG = 2048;
    /** 合法单帧长度上界（beta31：262144，仅为防异常大包，远高于实测帧长）。 */
    public static final int MAX_JPEG = 262144;
    /** 与上一帧长度相差超过该倍数时判为截断帧（文档 §5.4）。 */
    private static final int LEN_RATIO_LIMIT = 3;

    /**
     * 尾部 EOI 搜索容差（beta34，测试端《beta32 半幅与刷新慢》§4.1.1）。
     *
     * <p>正常帧必须以 {@code FF D9} 结尾；仪表定长缓冲可能在 EOI 之后追加极少量填充，
     * 因此在末尾 {@value #EOI_TAIL_TOL} 字节窗口内找 EOI 即可判「结构完整」，窗口外一律判截断。
     * <b>严禁再用「补一个 FF D9」的方式放行</b>——beta32 的半幅画面正是补出来的伪完整帧。
     */
    private static final int EOI_TAIL_TOL = 16;

    /** 单次读取硬上限，防对端返回异常大 body 撑爆内存。 */
    private static final int MAX_BUF = 512 * 1024;

    /**
     * 默认拉帧间隔（毫秒）：250 ms。
     *
     * <p>依据（测试端 v12 集成交接文档 §3.3）：仪表 mmhttp12 的发布节奏 PUB_MS=200，
     * 轮询取 200~300 ms 才能把每一拍都取走；仪表 RTT 实测 0.3~0.5 ms，四倍频的代价可忽略。
     * **任何降级/熔断分支都不得把它放大到分钟级。**
     */
    public static final int DEFAULT_POLL_MS = 250;
    /** 允许的间隔下界（实时档 80ms；环更新实测峰值约 7fps，80ms 轮询可逐帧捕获）。 */
    public static final int MIN_POLL_MS = 50;
    /** 允许的间隔上界（文档 §5.2：降频最低不得低于 2 s，这里放宽到 5 s 由配置自担）。 */
    public static final int MAX_POLL_MS = 5000;

    /** 当前实际拉帧间隔（可由 {@link #setPollMs(int)} 覆盖，默认 250 ms）。 */
    private static volatile int sPollMs = DEFAULT_POLL_MS;

    /** 连接超时。 */
    private static final int CONNECT_TIMEOUT_MS = 500;
    /** 读超时。 */
    private static final int READ_TIMEOUT_MS = 1500;
    /** 404（帧还没落盘）不计失败，短退避后重试。 */
    /** beta57：HTTP 响应头单次最多读这么多字节（mgrab 的头只有几行，超限即判协议异常）。 */
    private static final int HEAD_MAX = 4096;

    private static final int RETRY_404_MS = 200;
    /** 其它错误指数退避上限（文档 §5.3：1s→2s→4s→8s，不得退到 30 s 以上）。 */
    private static final int BACKOFF_MAX_MS = 8000;
    /** 连续失败达到该次数触发通道探针（文档 §5.3）。 */
    private static final int FAIL_PROBE_STREAK = 5;
    /**
     * 连续坏帧（HTTP 200 但 JPEG 不完整 / 解码失败）达到该次数才判链路异常。
     *
     * <p>mmhttp12.sh 静止时走 SAME hold、不重写 {@code cur.jpg}，帧内容与时间戳长时间不变是正常
     * 行为，因此不再保留「时间戳 age > 3000ms 判 STALE」的口径（原 STALE_MS 已删除），健康依据
     * 改为「HTTP 200 + 完整 JPEG（SOI..EOI）」。</p>
     */
    private static final int STALE_STREAK = 3;

    /**
     * 本机只读 HTTP 端点端口（仅监听 127.0.0.1）。
     *
     * <p>用途：WebView 用 &lt;img src="http://127.0.0.1:9998/latest.jpg"&gt; 直取最新帧，
     * 由 Chromium 网络栈下载解码，避免 base64 + evaluateJavascript 的 UI 线程开销。
     * 这是「车机内部」端点，与拉流目标 9999 完全无关。
     */
    public static final int HTTP_PORT = 9998;

    private static final int HTTP_MAX_FRAME = 512 * 1024;
    private static final int HTTP_BIND_MAX = 3;
    private static final long HTTP_BIND_RETRY_MS = 1000L;

    /** 帧回调（由 MinimapBridge 注册）。 */
    public interface FrameSink {
        void onFrame(byte[] jpeg, long atMs, String peer);

        /** 链路陈旧回调（age 连续超阈值）。默认空实现，不强制旧调用方实现。 */
        default void onStale(long ageMs) {
        }

        /** 取帧错误回调（连接失败 / 4xx / 5xx）。默认空实现。 */
        default void onError(String code, Throwable t) {
        }
    }

    private static volatile FrameSink sSink;
    private static volatile boolean sRunning;
    private static volatile Thread sWorker;

    private static volatile int sFrames;
    private static volatile int sBad;
    private static volatile int sEmpty;
    private static volatile int sLastW = -1;
    private static volatile int sLastH = -1;
    private static volatile boolean sSofOk;
    private static volatile long sLastMs;
    private static volatile long sBytes;
    private static volatile String sPeer = "";
    private static volatile String sLastErr = "";
    private static volatile String sLastMd5 = "";
    private static volatile long sStartedAt;

    // ---- HTTP 拉流统计 ----
    private static volatile int sGets;
    private static volatile int sFails;
    /** beta57：mgrab 侧「本轮没取到帧」的 503 次数（正常态，非链路故障）。 */
    private static volatile int s503s;
    private static volatile int s404s;
    private static volatile int sSame;
    /** 静态画面心跳：连续相同帧每 N 拍也回调一次 sink，便于刚打开的地图/新挂载的接收端立即拿到最新帧 */
    private static volatile int sSameNotify;
    private static volatile int sLenBad;
    private static volatile long sLastOkMs;
    private static volatile boolean sStale;
    private static volatile long sStaleAgeMs = -1L;
    private static volatile int sStaleStreak;
    private static volatile String sRemoteHost = "";
    private static volatile int sRemotePort = PORT;
    /** beta39：ADB 隧道回退记忆（避免每次 250ms 都先直连失败一次），过期后重试直连以自动恢复。 */
    private static volatile long sTunnelUntil = 0L;
    private static final long TUNNEL_RETRY_DIRECT_MS = 30000L;
    private static final long TUNNEL_MIN_POLL_MS = 800L;
    private static volatile String sRemote = "";

    // ---- 最新帧缓存 ----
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

    /** beta31 可观测性：拉帧序号（单调递增）、最近一次请求时间、连续失败计数。 */
    private static volatile long sPullSeq;
    private static volatile long sLastPullMs;
    private static volatile int sFailStreak;
    /** 上一帧长度，用于「与上一帧相差超过 3 倍判截断」的判据。 */
    private static volatile int sPrevLen;
    /** beta32：最近一拍的原始字节数 / 通过校验字节数 / 是否通过 / 是否解码成功 / 末 4 字节。 */
    private static volatile int sLastRawLen;
    private static volatile int sLastAccLen;
    private static volatile boolean sLastAccepted;
    private static volatile boolean sLastDecodeOk;
    private static volatile String sLastTail4 = "";
    /** beta32：连续结构性坏帧数（解密失败/结构不符），不计入连接级熔断。 */
    private static volatile int sBadStreak;
    /** 长度异常连续次数（连续 2 次即接受新长度，避免永久丢弃）。 */
    private static volatile int sLenOutliers;
    /** beta34：本帧尾部 EOI 偏移（=EOI 下标+2），-1 表示未找到。 */
    private static volatile int sLastEoiPos = -1;
    /** beta34：本帧是否被判为截断帧（结构不完整，绝不发布）。 */
    private static volatile boolean sLastTruncated;
    /** beta34：累计通过完整校验并发布的帧数，与 sPullSeq 之比即 accept_ratio。 */
    private static volatile long sAcceptedFrames;

    private static volatile ServerSocket sHttpServer;
    private static volatile Thread sHttpWorker;
    private static volatile String sHttpErr = "";
    private static volatile int sHttpBindFails;

    /**
     * 设置拉帧间隔（毫秒），自动夹到 [{@link #MIN_POLL_MS}, {@link #MAX_POLL_MS}]。
     *
     * <p>beta31：拉帧节奏只允许由这里/配置调整，且**熔断、降级、UI 状态一律不得修改它**（测试端 v2 §5.2）。
     */
    public static void setPollMs(int ms) {
        int v = ms;
        if (v < MIN_POLL_MS) {
            v = MIN_POLL_MS;
        }
        if (v > MAX_POLL_MS) {
            v = MAX_POLL_MS;
        }
        sPollMs = v;
        Log.i(TAG, "pull| poll_ms=" + v);
    }

    public static int pollMs() {
        return sPollMs;
    }

    /** 拉帧连续失败次数（仅用于触发通道探针，不再作为熔断闸门）。 */
    public static int failStreak() {
        return sFailStreak;
    }

    /** 最近一次拉帧请求的时间戳（无论成败）。 */
    public static long lastPullMs() {
        return sLastPullMs;
    }

    /** 是否需要做一次 30510 通道探针（连续失败达阈值后置位，由 MinimapBridge 消费后清零）。 */
    public static boolean consumeProbeRequest() {
        if (sFailStreak < FAIL_PROBE_STREAK) {
            return false;
        }
        sFailStreak = 0;
        Log.w(TAG, "heal| probe_request=1 (拉帧连续失败达 " + FAIL_PROBE_STREAK + " 次)");
        return true;
    }

    /** 设置拉流目标（仪表 IP + HTTP 端口）。由 MinimapBridge 在启动前注入。 */
    public static void setRemote(String host, int port) {
        String h = (host == null ? "" : host.trim());
        if (h.length() == 0) {
            h = DEFAULT_HOST;
        }
        sRemoteHost = h;
        sRemotePort = port > 0 ? port : PORT;
        sRemote = h + ":" + sRemotePort;
    }

    public static String remote() {
        String r = sRemote;
        if (r == null || r.length() == 0) {
            return DEFAULT_HOST + ":" + sRemotePort;
        }
        return r;
    }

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

    public static int lastFrameWidth() {
        return sLastW;
    }

    public static int lastFrameHeight() {
        return sLastH;
    }

    public static boolean lastFrameSofOk() {
        return sSofOk;
    }

    /** 兼容旧字段：新链路没有「空连接」概念，恒返回 0。 */
    public static int emptyConns() {
        return sEmpty;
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

    public static boolean stale() {
        return sStale;
    }

    public static long staleAgeMs() {
        return sStaleAgeMs;
    }

    public static int getCount() {
        return sGets;
    }

    public static int failCount() {
        return sFails;
    }

    /** beta57：503（mgrab 本轮无帧）累计次数。 */
    public static int noFrameCount() {
        return s503s;
    }

    public static int miss404() {
        return s404s;
    }

    public static int sameCount() {
        return sSame;
    }

    public static long lastOkMs() {
        return sLastOkMs;
    }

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

    public static byte[] previous() {
        Frame f = sPrevFrame;
        return f == null ? null : f.jpeg;
    }

    /** 本机 9998 端点状态（bind 失败原因）。拉流错误见 {@link #lastError()}。 */
    public static String httpErr() {
        return sHttpErr == null ? "" : sHttpErr;
    }

    public static int httpBindFails() {
        return sHttpBindFails;
    }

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
        long okAge = sLastOkMs == 0 ? -1L : (now - sLastOkMs);
        StringBuilder sb = new StringBuilder(512);
        sb.append("\"running\":").append(sRunning)
          .append(",\"mode\":\"http_pull\"")
          .append(",\"port\":").append(sRemotePort)
          .append(",\"remote\":\"").append(remote()).append('"')
          .append(",\"frames_rx\":").append(sFrames)
          .append(",\"bad_frames\":").append(sBad)
          .append(",\"last_frame_ms\":").append(sLastMs)
          .append(",\"last_frame_bytes\":").append(sBytes)
          .append(",\"empty_conns\":").append(sEmpty)
          .append(",\"last_frame_w\":").append(sLastW)
          .append(",\"last_frame_h\":").append(sLastH)
          .append(",\"last_frame_sof_ok\":").append(sSofOk)
          .append(",\"last_frame_md5\":\"").append(sLastMd5 == null ? "" : sLastMd5).append('"')
          .append(",\"peer\":\"").append(sPeer == null ? "" : sPeer).append('"')
          .append(",\"rx_started_ms\":").append(sStartedAt == 0 ? 0L : (now - sStartedAt))
          .append(",\"rx_err\":\"").append(sLastErr == null ? "" : sLastErr.replace('"', '\'')).append('"')
          .append(",\"http_gets\":").append(sGets)
          .append(",\"http_fails\":").append(sFails)
          .append(",\"http_404\":").append(s404s)
          .append(",\"http_503\":").append(s503s)
          .append(",\"http_same\":").append(sSame)
          .append(",\"http_len_bad\":").append(sLenBad)
          .append(",\"http_ok_age_ms\":").append(okAge)
          .append(",\"stale\":").append(sStale)
          .append(",\"stale_age_ms\":").append(sStaleAgeMs)
          .append(",\"http_port\":").append(HTTP_PORT)
          .append(",\"http_err\":\"").append(sHttpErr == null ? "" : sHttpErr.replace('"', '\'')).append('"')
          .append(",\"http_bind_fails\":").append(sHttpBindFails)
          .append(",\"http_seq\":").append(f == null ? 0L : f.seq)
          // beta31：拉帧健康度，供界面与现场 logcat 直接判断「是否在拉、多久拉一次」
          .append(",\"poll_ms\":").append(sPollMs)
          .append(",\"last_pull_ms\":").append(sLastPullMs == 0L ? -1L : (now - sLastPullMs))
          .append(",\"fail_streak\":").append(sFailStreak)
          .append(",\"latest_bytes\":").append(f == null ? 0 : f.jpeg.length)
          .append(",\"latest_seq\":").append(f == null ? 0L : f.seq)
          .append(",\"latest_age_ms\":").append(latestAge)
          .append(",\"last_push_age_ms\":").append(latestAge)
          .append(",\"latest_md5\":\"").append(f == null ? "" : f.md5).append('"')
          // beta32：帧校验可观测字段。accepted=0 而 raw_len>0 即「收到字节但没通过校验」，
          // 这是上一版「自检正常、帧率在涨、画面空白」的唯一可复现指标。
          .append(",\"last_raw_len\":").append(sLastRawLen)
          .append(",\"last_acc_len\":").append(sLastAccLen)
          .append(",\"last_accepted\":").append(sLastAccepted)
          .append(",\"last_decode_ok\":").append(sLastDecodeOk)
          .append(",\"last_tail4\":\"").append(sLastTail4 == null ? "" : sLastTail4).append('"')
          .append(",\"bad_streak\":").append(sBadStreak)
          // beta34：截断判据可观测字段（测试端 §6 验收：last_truncated=true 时不得发布，
          // last_eoi_pos>=0 才允许 accepted=1；accept_ratio 用来量化源端截断比例）。
          .append(",\"last_eoi_pos\":").append(sLastEoiPos)
          .append(",\"last_truncated\":").append(sLastTruncated)
          .append(",\"accepted_frames\":").append(sAcceptedFrames)
          .append(",\"accept_ratio\":").append(acceptRatio());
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
        b.setContentTitle("仪表小地图拉流")
                .setContentText("HTTP 拉取 " + remote() + FRAME_PATH)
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
                pollLoop();
            }
        }, "mm-http-pull");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        sWorker = t;
        t.start();
        startHttp();
    }

    /** 拉流主循环：串行、固定间隔、错误指数退避。 */
    private void pollLoop() {
        int rc = 2;
        long backoff = 0L;
        while (sRunning) {
            // beta31：整个循环体做兜底保护。此前一旦循环内出现未捕获 Error（如解码/分配失败），
            // "mm-http-pull" 线程会静默退出，于是拉帧彻底停住、界面停留在最后一张旧帧，
            // 而 9998 侧看起来仍在服务（测试端 v2 §3.4 的「0 次新建连接 + 死帧」即此形态）。
            try {
            long t0 = System.currentTimeMillis();
            try {
                rc = pollOnce();
            } catch (Throwable t) {
                rc = 2;
                sLastErr = "poll:" + t.getClass().getSimpleName();
            }
            if (!sRunning) {
                break;
            }
            long elapsed = System.currentTimeMillis() - t0;
            /* beta39：ADB 隧道模式开一条 shell 流约 0.25s，轮询下限放宽到 800ms，避免 adbd 连接风暴 */
            long tunnelMin = (AdbTunnel.preferAdb() || System.currentTimeMillis() < sTunnelUntil)
                    ? TUNNEL_MIN_POLL_MS : 0L;
            long wait;
            if (rc == 0) {
                backoff = 0L;
                sFailStreak = 0;
                wait = sPollMs - elapsed;
                if (wait < 10L) {
                    wait = 10L;
                }
            } else if (rc == 1) {
                // 404：仪表还没落盘第一帧，短退避即可，不计失败
                backoff = 0L;
                wait = RETRY_404_MS;
            } else if (rc == 3) {
                // beta32：结构性坏帧（能收到字节，但不构成合法帧）。这不是"连接不通"，
                // 严禁走指数退避、严禁累加 fail_streak —— 否则上游写帧缺陷会把整条链路
                // 打入熔断，表现为"自检链路正常、帧率也在涨，但永远没画面"（测试端 §4 P1）。
                backoff = 0L;
                sFailStreak = 0;
                wait = sPollMs - elapsed;
                if (wait < 50L) {
                    wait = 50L;
                }
                Log.w(TAG, "pull| seq=" + sPullSeq + " http=" + (sLastRawLen > 0 ? 200 : 0)
                        + " raw_len=" + sLastRawLen + " acc_len=0 accepted=0 decode_ok=0 tail4="
                        + sLastTail4 + " changed=0 err=" + sLastErr + " bad_streak=" + sBadStreak);
                FrameSink sink = sSink;
                if (sink != null) {
                    try {
                        sink.onError(sLastErr, null);
                    } catch (Throwable ignore) {
                    }
                }
            } else {
                sFailStreak++;
                backoff = backoff == 0L ? 200L : Math.min(backoff * 2L, BACKOFF_MAX_MS);
                wait = backoff;
                Log.w(TAG, "pull| seq=" + sPullSeq + " http=0 raw_len=" + sLastRawLen
                        + " acc_len=0 accepted=0 decode_ok=0 tail4=" + sLastTail4
                        + " changed=0 err=" + sLastErr
                        + " backoff_ms=" + wait + " fail_streak=" + sFailStreak);
                FrameSink sink = sSink;
                if (sink != null) {
                    try {
                        sink.onError(sLastErr, null);
                    } catch (Throwable ignore) {
                    }
                }
            }
            if (tunnelMin > 0) {
                long minWait = tunnelMin - elapsed;
                if (minWait > wait) {
                    wait = minWait;
                }
            }
            sleep(wait);
            } catch (Throwable loopErr) {
                // 兜底：任何溢出循环的异常都只让本拍失败，不允许线程退出
                sLastErr = "loop:" + loopErr.getClass().getSimpleName();
                Log.w(TAG, "pull| loop error, continue: " + sLastErr);
                sleep(1000);
            }
        }
        sRunning = false;
    }

    /**
     * 拉一次帧。
     *
     * @return 0=成功取到合法帧；1=404（帧未就绪，不算失败）；2=失败（连接/状态码/校验）
     */
    private int pollOnce() {
        String r = remote();
        long pullAt = System.currentTimeMillis();
        long interval = sLastPullMs == 0L ? 0L : pullAt - sLastPullMs;
        sLastPullMs = pullAt;
        sPullSeq++;
        Socket sock = null;
        AdbTunnel.TunnelStream ts = null;
        InputStream in = null;
        try {
            // beta57（新地图链路 mmgrab）：mgrab.sh 的 HTTP 端点写法是
            //   printf 'HTTP/1.1 200 OK\r\n...' ; cat cur.jpg | nc -l -p 18080 -w 3
            // 服务端**从不读取请求字节**。若客户端按常规发出 GET /frame.jpg，请求会滞留在
            // 服务端 socket 未读缓冲里，nc 关闭连接时内核回 RST，可能连响应体一起丢掉
            // （现象就是日志刷 Connection reset / 读到的字节数远小于 Content-Length）。
            // 所以这里走裸 TCP：连上后不写任何字节，直接读响应头，再按 Content-Length 读满帧体。
            // 契约依据《仪表堆内 JPEG 取帧集成技术文档》§4.3 与 §6.1 C1~C3（短连接、一连接一帧）。
            String host = (sRemoteHost == null || sRemoteHost.length() == 0) ? DEFAULT_HOST : sRemoteHost;
            int port = sRemotePort > 0 ? sRemotePort : PORT;
            /* beta39：直连被车机系统按 UID 拦截时自动改走本机 ADB shell 隧道（toybox nc）；
             * adb 模式下强制走隧道；auto 回退后记忆 30s，避免高频轮询反复直连失败。 */
            boolean preferTunnel = AdbTunnel.preferAdb();
            boolean cachedTunnel = !preferTunnel && System.currentTimeMillis() < sTunnelUntil;
            if (preferTunnel) {
                ts = AdbTunnel.openTcp(getApplicationContext(), host, port, CONNECT_TIMEOUT_MS);
                ts.setReadTimeout(READ_TIMEOUT_MS);
            } else if (cachedTunnel) {
                try {
                    ts = AdbTunnel.openTcp(getApplicationContext(), host, port, CONNECT_TIMEOUT_MS);
                    ts.setReadTimeout(READ_TIMEOUT_MS);
                } catch (java.io.IOException te) {
                    sTunnelUntil = 0L;
                    cachedTunnel = false;
                    ts = null;
                }
            }
            if (ts == null) {
                Socket s = new Socket();
                try {
                    s.setReuseAddress(true);
                    s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                    s.setSoTimeout(READ_TIMEOUT_MS);
                    sock = s;
                } catch (java.io.IOException ce) {
                    try { s.close(); } catch (Throwable ignore) { }
                    if (AdbTunnel.allowed(getApplicationContext())) {
                        ts = AdbTunnel.openTcp(getApplicationContext(), host, port, CONNECT_TIMEOUT_MS);
                        ts.setReadTimeout(READ_TIMEOUT_MS);
                        sTunnelUntil = System.currentTimeMillis() + TUNNEL_RETRY_DIRECT_MS;
                        Log.i(TAG, "pull| direct blocked, use adb tunnel " + host + ":" + port);
                    } else {
                        throw ce;
                    }
                }
            }
            // v2.3.0beta35：仪表侧供帧改为 busybox httpd（GET /frame.jpg），
            // 必须发送标准 HTTP 请求行，再按 Content-Length 读满帧体。
            java.io.OutputStream out = sock != null ? sock.getOutputStream() : ts.getOutputStream();
            String req = "GET " + FRAME_PATH + " HTTP/1.0\r\nHost: " + host
                    + "\r\nConnection: close\r\n\r\n";
            out.write(req.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            out.flush();
            in = new BufferedInputStream(sock != null ? sock.getInputStream() : ts.getInputStream(), 8192);
            String head = readHeader(in, HEAD_MAX);
            if (head == null) {
                // 连上了但头都没读到（nc 尚未 accept / 采集端正忙）：保持上一帧，按失败短退避
                sFails++;
                sLastErr = "no_head";
                return 2;
            }
            int code = statusOf(head);
            if (code == 404 || code == 503) {
                // beta57：mgrab.sh 本轮没取到帧时按契约返回 503 + "no frame"，
                // 这属于采集端正常抖动（定位未成功 / 堆窗口内无 SOI），不是链路故障：
                // 保持上一帧、短退避、绝不累加 fail_streak、更不得清屏（文档 §4.3 / §6.5）。
                if (code == 503) {
                    s503s++;
                    sLastErr = "http_503_no_frame";
                } else {
                    s404s++;
                    sLastErr = "http_404";
                }
                return 1;
            }
            if (code != 200) {
                sFails++;
                sLastErr = "http_" + code;
                return 2;
            }
            int cl = contentLengthOf(head);
            String lm = headerOf(head, "Last-Modified");
            String dt = headerOf(head, "Date");
            byte[] body = readFully(in, cl);
            // beta32：先记录"收到的原始字节数 + 末 4 字节"，被拒时日志也能看到真实数据，
            // 不会再出现「len=0 让人误以为没收到数据」的误导字段。
            sLastRawLen = body.length;
            sLastTail4 = tail4(body);
            sLastAccLen = 0;
            sLastAccepted = false;
            sLastDecodeOk = false;
            // L1：字节数必须与 Content-Length 一致（截断帧是仪表侧 short write 的典型症状）
            if (cl > 0 && body.length != cl) {
                sLenBad++;
                // beta34：短读即截断帧，与尾部无 EOI 同等对待，绝不发布。
                // beta57：改归 rc=3（结构性坏帧语义）——mgrab 用 nc 吐帧，收尾时偶发半包是
                // 采集端自愈过程中的正常抖动，绝不能计入连接级熔断，否则 5 Hz 链路会被拖成
                // 指数退避（文档 §4.3「失败立即跳过，不阻塞下一拍」）。
                sLastTruncated = true;
                sLastEoiPos = -1;
                sLastErr = "len_mismatch:" + body.length + "/" + cl;
                return 3;
            }
            byte[] jpeg = pickJpeg(body);
            if (jpeg == null) {
                // 结构性坏帧：计入 sBad/sBadStreak，但**不计连接级熔断**，
                // 按正常间隔继续拉，避免因上游写帧缺陷把整条链路熔断掉（测试端 §4 P1）。
                sBad++;
                sBadStreak++;
                sLastErr = "bad_frame:" + body.length
                        + (sLastTruncated ? ":truncated" : ":structural");
                // beta34：连续坏帧达阈值必须置 stale，让界面显「信号中断」；
                // 否则会把上一帧残缺画面继续挂在屏上，看起来就是「半幅定格」。
                if (sBadStreak >= STALE_STREAK) {
                    sStale = true;
                }
                Log.w(TAG, "pull| seq=" + sPullSeq + " raw_len=" + body.length
                        + " acc_len=0 accepted=0 decode_ok=0 tail4=" + sLastTail4
                        + " eoi_pos=" + sLastEoiPos + " truncated=" + (sLastTruncated ? 1 : 0)
                        + " bad_streak=" + sBadStreak + " err=" + sLastErr);
                return 3;
            }
            sBadStreak = 0;
            sLastAccepted = true;
            sLastAccLen = jpeg.length;
            sLastDecodeOk = decodable(jpeg);
            // L4（beta31）：与上一帧长度相差超过 3 倍判为截断帧/残帧丢弃。
            // 连续 2 次相同异常则接受新长度，避免因画面真的突变而永久丢弃。
            if (sPrevLen > 0) {
                boolean outlier = jpeg.length > sPrevLen * LEN_RATIO_LIMIT
                        || jpeg.length * LEN_RATIO_LIMIT < sPrevLen;
                if (outlier) {
                    sLenOutliers++;
                    if (sLenOutliers < 2) {
                        sBad++;
                        sBadStreak++;
                        sLastAccepted = false;
                        sLastErr = "len_outlier:" + sPrevLen + "->" + jpeg.length;
                        Log.w(TAG, "pull| seq=" + sPullSeq + " raw_len=" + body.length
                                + " acc_len=" + jpeg.length + " accepted=0 decode_ok=0 tail4="
                                + sLastTail4 + " changed=0 err=len_outlier prev=" + sPrevLen);
                        return 3;
                    }
                    Log.w(TAG, "pull| len_outlier accepted twice, rebase prev=" + sPrevLen
                            + " now=" + jpeg.length);
                }
            }
            sLenOutliers = 0;
            sPrevLen = jpeg.length;
            long now = System.currentTimeMillis();
            // mmhttp10：完整帧（HTTP 200 + SOI..EOI）到达即刷新 sLastOkMs，作为唯一健康依据。
            // 画面静止时 cur.jpg 不重写、内容与时间戳都不变，但那不算异常，这里不做任何
            // 「多久没变化」的判定；陈旧口径已从 checkFreshness 中移除。
            // 紧邻的两行仍把「坏帧次数」清零，自愈只在连续 HTTP 失败 / 解码失败时触发。
            // 独立判定是否真的陈旧（两套判据互不覆盖）。
            sStale = false;
            sStaleStreak = 0;
            sAcceptedFrames++;
            sGets++;
            sLastOkMs = now;
            sLastMs = now;
            sBytes = jpeg.length;
            sPeer = r;
            sLastErr = "";
            sFrames++;
            int[] sof = sofDim(jpeg);
            sSofOk = sof != null;
            sLastW = sof == null ? -1 : sof[0];
            sLastH = sof == null ? -1 : sof[1];
            String md5 = md5Hex(jpeg);
            boolean changed = !md5.equals(sLastMd5);
            boolean notify = changed;
            if (changed) {
                sLastMd5 = md5;
                sSameNotify = 0;
                publishFrame(jpeg, md5, now, r);
            } else {
                // 静态画面：帧内容一模一样，不用重绘，但链路是活的（sLastMs 已刷新）
                sSame++;
                sSameNotify++;
                if (sSameNotify >= 12) {   // ~1s @80ms：相同帧也回调一次，供新打开的视图补帧
                    sSameNotify = 0;
                    notify = true;
                }
            }
            checkFreshness(lm, dt);
            // beta32：每拍一条拉帧日志（1 s 一条，量可控），字段按测试端《帧校验缺陷 v1》§4 P1 扩展：
            // http 记录真实状态码（旧实现恒为 "-"）；raw_len 是收到的字节数、acc_len 是通过校验的字节数
            // （旧 len 语义混淆，会被误读成"没收到数据"）；tail4 直接暴露尾部是否为零填充。
            // beta35：80ms 轮询下不再每拍写日志（12.5 行/秒会刷爆 logcat/磁盘）；变化帧全记，静止每 25 拍一条
            if (changed || (sPullSeq % 25L) == 0L) {
                Log.i(TAG, "pull| seq=" + sPullSeq + " interval_ms=" + interval + " http=" + code
                        + " raw_len=" + body.length + " acc_len=" + jpeg.length + " accepted=1"
                        + " decode_ok=" + (sLastDecodeOk ? 1 : 0) + " tail4=" + sLastTail4
                        + " eoi_pos=" + sLastEoiPos + " ratio=" + acceptRatio()
                        + " md5=" + shortMd5(md5) + " changed=" + (changed ? 1 : 0) + " err=");
            }
            FrameSink sink = sSink;
            if (sink != null && notify) {
                try {
                    sink.onFrame(jpeg, now, r);
                } catch (Throwable t) {
                    Log.w(TAG, "sink failed: " + t);
                }
            }
            return 0;
        } catch (Throwable t) {
            sFails++;
            sLastErr = "get:" + t.getClass().getSimpleName();
            return 2;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignore) {
                }
            }
            if (ts != null) {
                try {
                    ts.close();
                } catch (Throwable ignore) {
                }
            }
            if (sock != null) {
                try {
                    sock.close();
                } catch (Throwable ignore) {
                }
            }
        }
    }

    /**
     * 链路新鲜度：只把 {@code age = Date - Last-Modified} 记为诊断值，<b>不再据此判 STALE</b>。
     *
     * <p>mmhttp12.sh 在画面静止时走 SAME hold 分支：{@code cur.jpg} 内容与上一帧一致时不再重写
     * 文件，Last-Modified 会长时间不变，age 持续增长属正常行为，与链路健康无关。判活依据统一为
     * 「HTTP 200 且拿到完整 JPEG（SOI..EOI）」，由 {@link #sLastOkMs} 与坏帧计数体现；自愈只在
     * 连续 HTTP 失败 / 解码失败（{@link #sBadStreak}）时触发。</p>
     *
     * <p>若此处按 age 置 STALE 并回调 {@code onStale}，上层会当成断流触发自愈重启，形成
     * 「画面静止 → 误判断流 → 反复重启取帧进程」的死循环，故必须永不置 STALE。</p>
     */
    private static void checkFreshness(String lastModified, String dateHeader) {
        long tlm = parseHttpDate(lastModified);
        long tdt = parseHttpDate(dateHeader);
        long age = -1L;
        if (tlm > 0 && tdt > 0) {
            age = tdt - tlm;
            if (age < 0) {
                age = 0;
            }
        }
        sStaleAgeMs = age; // 仅诊断：SAME hold 下持续增长属预期
        sStaleStreak = 0;
        sStale = false;
    }

    private static final String[] HTTP_DATE_PATTERNS = {
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
    };

    /** 解析 RFC1123 时间头，失败返回 0。 */
    static long parseHttpDate(String s) {
        if (s == null || s.length() == 0) {
            return 0L;
        }
        for (String p : HTTP_DATE_PATTERNS) {
            try {
                SimpleDateFormat f = new SimpleDateFormat(p, Locale.US);
                f.setTimeZone(TimeZone.getTimeZone("GMT"));
                Date d = f.parse(s.trim());
                if (d != null) {
                    return d.getTime();
                }
            } catch (Throwable ignore) {
            }
        }
        return 0L;
    }

    /**
     * 帧校验（beta32 按测试端《小地图空白_帧校验缺陷 v1》§4 改造）：以「能否解码」为准，不再要求 EOI。
     *
     * <p>现场实测：仪表 9999 当前输出的帧为 21979 字节，SOI/JFIF/SOF/SOS 结构完整、PIL 可正常解出
     * 660×660 RGB（含车辆图标与导航线），但<b>尾部 896 字节被 0x00 定长缓冲填充、全文无 EOI</b>。
     * beta31 以「末 2 字节必须是 FF D9」为硬判据，于是每一帧都被判 bad_frame，从未进入解码，
     * 主页小地图因此持续空白。
     *
     * <p>新判据：
     * <ol>
     *   <li>必须以 SOI {@code FF D8 FF} 开头（允许槽内偏移，偏移量由 cropJpeg 兜底定位）；</li>
     *   <li>长度落在 [{@link #MIN_JPEG}, {@link #MAX_JPEG}]；</li>
     *   <li>{@link BitmapFactory} 以 {@code inJustDecodeBounds} 能解析出正宽高（等价于"可解码"，
     *       只读头部、不解像素，1 fps 下开销可忽略）；</li>
     *   <li><b>尾部必须有 EOI</b>（{@link #findTailEoi}，容差 {@link #EOI_TAIL_TOL} 字节）；
     *       缺 EOI 一律判截断帧返回 null，<b>不补</b> {@code FF D9}（beta34）。</li>
     * </ol>
     */
    static byte[] pickJpeg(byte[] body) {
        sLastEoiPos = -1;
        byte[] j = pickJpegRaw(body);
        if (j == null) {
            sLastAccepted = false;
            return null;
        }
        // beta34：结构完整（含 EOI）已在 pickJpegRaw 内确认，这里只做「能否解码」的辅助判定。
        // 解码判定只读 SOF 头，截断帧同样能过——所以它<b>不得</b>作为放行依据（beta32 半幅根因）。
        if (!decodable(j)) {
            sLastTruncated = false;
            return null;
        }
        sLastTruncated = false;
        return j;
    }

    /**
     * 结构层校验（beta34）：SOI + 长度区间 + 尾部零填充剥离 + <b>尾部 EOI 必需</b>，不做解码。
     *
     * <p>{@code mmhttp12.sh} 已保证落到 {@code cur.jpg} 的是完整帧（以 EOI 结尾）；这里再独立
     * 校验一次，任何缺 EOI 的帧一律判截断，不补尾标记、不发布。
     */
    private static byte[] pickJpegRaw(byte[] body) {
        if (body == null || body.length < 4) {
            sLastTruncated = true;
            return null;
        }
        int n = body.length;
        boolean soi = (body[0] & 0xFF) == 0xFF && (body[1] & 0xFF) == 0xD8
                && (body[2] & 0xFF) == 0xFF;
        byte[] out = (soi && n > MIN_JPEG && n < MAX_JPEG) ? trimZeroTail(body, 0, n) : cropJpeg(body);
        if (out == null || out.length < 4) {
            sLastTruncated = true;
            return null;
        }
        int e = findTailEoi(out, out.length);
        if (e < 0) {
            sLastTruncated = true;
            return null;
        }
        sLastTruncated = false;
        sLastEoiPos = e;
        if (e < out.length) {
            // EOI 之后若还残留极少量字节，裁到 EOI 为止，产出严格以 FF D9 结尾的帧。
            out = slice(out, 0, e);
        }
        if (out.length < MIN_JPEG || out.length > MAX_JPEG) {
            return null;
        }
        return out;
    }

    /**
     * 尾部 {@link #EOI_TAIL_TOL} 字节窗口内最后一个 EOI 的结束偏移（EOI 下标 + 2），找不到返回 -1。
     *
     * <p>取「窗口内最后一个」而不是首个：JPEG 可内嵌缩略图（自带 EOI），首个 EOI 会把帧裁成极小图。
     */
    static int findTailEoi(byte[] b, int end) {
        if (b == null || end < 2) {
            return -1;
        }
        int from = end - EOI_TAIL_TOL - 2;
        if (from < 0) {
            from = 0;
        }
        for (int i = end - 2; i >= from; i--) {
            if ((b[i] & 0xFF) == 0xFF && (b[i + 1] & 0xFF) == 0xD9) {
                return i + 2;
            }
        }
        return -1;
    }

    /** 尾部窗口内是否有 EOI（{@link #findTailEoi} 的布尔封装）。 */
    static boolean tailHasEoi(byte[] b, int end) {
        return findTailEoi(b, end) >= 0;
    }

    /** 接受率 = 已发布帧数 / 累计拉取次数（0~1，三位小数），供现场判断源端截断比例。 */
    static double acceptRatio() {
        long pulls = sPullSeq;
        if (pulls <= 0L) {
            return 0.0d;
        }
        long acc = sAcceptedFrames;
        if (acc > pulls) {
            acc = pulls;
        }
        return Math.round(((double) acc / (double) pulls) * 1000.0d) / 1000.0d;
    }

    /**
     * 剥离尾部 0x00 填充（仪表定长缓冲写入的产物）。
     *
     * <p>注意：JPEG 熵编码数据本身可能出现 0x00 字节，但<b>以 0x00 结尾的连续块</b>不可能是紧跟在
     * SOS 数据之后的合法扫描数据延续——真正末尾一定有 EOI(FF D9) 或（本机仪表情况下）零填充。
     * 因此从尾部向内剥 0x00 是安全的：剥完由 {@link #findTailEoi} 判尾部 EOI，缺 EOI 即截断。
     */
    static byte[] trimZeroTail(byte[] raw, int off, int end) {
        int e = end;
        while (e > off + MIN_JPEG && (raw[e - 1] & 0xFF) == 0x00) {
            e--;
        }
        if (e == end) {
            return end == raw.length && off == 0 ? raw : slice(raw, off, end);
        }
        return slice(raw, off, e);
    }

    private static byte[] slice(byte[] raw, int off, int end) {
        byte[] out = new byte[end - off];
        System.arraycopy(raw, off, out, 0, out.length);
        return out;
    }

    /** 能否解码：只用 inJustDecodeBounds 读头部尺寸，不分配像素。 */
    static boolean decodable(byte[] j) {
        if (j == null || j.length < MIN_JPEG) {
            return false;
        }
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(j, 0, j.length, o);
            return o.outWidth > 0 && o.outHeight > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 末 4 字节十六进制，如 {@code dbdcffd9}（带 EOI）/ {@code 00000000}（零填充），供现场日志直读。 */
    static String tail4(byte[] b) {
        if (b == null || b.length < 4) {
            return "----";
        }
        StringBuilder sb = new StringBuilder(8);
        for (int i = b.length - 4; i < b.length; i++) {
            int v = b[i] & 0xFF;
            if (v < 16) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    /**
     * 从原始窗口裁剪 JPEG：定位 SOI(FFD8FF)，再反向找最后一个 EOI(FFD9)。
     *
     * <p>beta34：<b>找不到 EOI 一律返回 null</b>（判截断帧）。beta32 曾退化为「取 SOI 到剥零位置」，
     * 那会把残缺扫描数据当整帧发布，正是半幅画面的来源。长度须落在
     * [{@link #MIN_JPEG}, {@link #MAX_JPEG}]，否则返回 null。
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
        // 从尾部向前找最后一个 EOI。JPEG 内部可能嵌入缩略图（自带 EOI），
        // 正向取首个 EOI 会把帧截断成极小图，从而被判非法丢弃。
        for (int i = raw.length - 2; i > soi; i--) {
            if ((raw[i] & 0xFF) == 0xFF && (raw[i + 1] & 0xFF) == 0xD9) {
                eoi = i + 2;
                break;
            }
        }
        if (eoi <= 0) {
            sLastTruncated = true;
            return null;
        }
        byte[] out = trimZeroTail(raw, soi, eoi);
        int len = out.length;
        if (len < MIN_JPEG || len > MAX_JPEG) {
            return null;
        }
        return out;
    }

    /**
     * 读 HTTP 响应头（读到空行为止）。
     *
     * <p>beta57：mgrab 的响应头是 {@code printf} 手写的，只有状态行 + 少量 header，
     * 这里逐字节读到 CRLFCRLF / LFLF 即停（不越界吃 body），超 {@link #HEAD_MAX} 或 EOF 前
     * 没读到空行一律返回 {@code null}，由调用方按「本拍无帧」处理。</p>
     */
    private static String readHeader(InputStream in, int max) throws Exception {
        StringBuilder sb = new StringBuilder(256);
        int b;
        while ((b = in.read()) >= 0) {
            sb.append((char) (b & 0xFF));
            int n = sb.length();
            if (n >= 4 && sb.charAt(n - 4) == '\r' && sb.charAt(n - 3) == '\n'
                    && sb.charAt(n - 2) == '\r' && sb.charAt(n - 1) == '\n') {
                break;
            }
            if (n >= 2 && sb.charAt(n - 2) == '\n' && sb.charAt(n - 1) == '\n') {
                break;
            }
            if (n > max) {
                return null;
            }
        }
        if (sb.length() == 0) {
            return null;
        }
        return sb.toString();
    }

    /** 从响应头首行解析状态码；解析不出返回 -1。 */
    private static int statusOf(String head) {
        if (head == null || !head.startsWith("HTTP/")) {
            return -1;
        }
        int sp = head.indexOf(' ');
        if (sp < 0) {
            return -1;
        }
        int end = Math.min(sp + 4, head.length());
        try {
            return Integer.parseInt(head.substring(sp + 1, end).trim());
        } catch (Throwable ignore) {
            return -1;
        }
    }

    /** 解析 Content-Length；缺失或非法返回 -1（此时按读到 EOF 处理，再校验 SOI/EOI）。 */
    private static int contentLengthOf(String head) {
        String v = headerOf(head, "Content-Length");
        if (v == null || v.length() == 0) {
            return -1;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (Throwable ignore) {
            return -1;
        }
    }

    /** 取某个响应头的值（大小写不敏感，只匹配行首）。 */
    private static String headerOf(String head, String name) {
        if (head == null || name == null) {
            return null;
        }
        String lower = head.toLowerCase(Locale.US);
        String key = name.toLowerCase(Locale.US) + ":";
        int from = 0;
        while (true) {
            int idx = lower.indexOf(key, from);
            if (idx < 0) {
                return null;
            }
            boolean lineStart = idx == 0 || lower.charAt(idx - 1) == '\n';
            if (lineStart) {
                int eol = lower.indexOf('\n', idx);
                String v = head.substring(idx + key.length(), eol < 0 ? head.length() : eol);
                return v.trim();
            }
            from = idx + 1;
        }
    }

    private static byte[] readFully(InputStream in, int contentLength) throws Exception {
        int cap = (contentLength > 0 && contentLength <= MAX_BUF) ? contentLength : 8192;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(Math.max(cap, 8192));
        byte[] buf = new byte[8192];
        while (bos.size() < MAX_BUF) {
            int n = in.read(buf);
            if (n <= 0) {
                break;
            }
            bos.write(buf, 0, n);
            if (contentLength > 0 && bos.size() >= contentLength) {
                break;
            }
        }
        return bos.toByteArray();
    }

    /** 解析 JPEG 的 SOF 段尺寸（SOF0 FFC0 / SOF2 FFC2）。返回 {宽, 高}，失败 null。 */
    static int[] sofDim(byte[] j) {
        if (j == null || j.length < 8) {
            return null;
        }
        int i = 2;
        while (i + 3 < j.length) {
            if ((j[i] & 0xFF) != 0xFF) {
                i++;
                continue;
            }
            int m = j[i + 1] & 0xFF;
            if (m == 0xD8 || m == 0xD9 || m == 0x01 || (m >= 0xD0 && m <= 0xD7)) {
                i += 2;
                continue;
            }
            if (m == 0xC0 || m == 0xC2) {
                if (i + 9 >= j.length) {
                    return null;
                }
                int h = ((j[i + 5] & 0xFF) << 8) | (j[i + 6] & 0xFF);
                int w = ((j[i + 7] & 0xFF) << 8) | (j[i + 8] & 0xFF);
                if (w <= 0 || h <= 0) {
                    return null;
                }
                return new int[]{w, h};
            }
            if (i + 3 >= j.length) {
                return null;
            }
            int seg = ((j[i + 2] & 0xFF) << 8) | (j[i + 3] & 0xFF);
            if (seg < 2) {
                return null;
            }
            i += 2 + seg;
        }
        return null;
    }

    /** 日志用短摘要（前 12 位），避免日志行过长。 */
    static String shortMd5(String md5) {
        if (md5 == null) {
            return "";
        }
        return md5.length() > 12 ? md5.substring(0, 12) : md5;
    }

    static String md5Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(data);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    // ---------------- 本机 9998 只读端点（前端 <img> 直取最新帧） ----------------

    private void startHttp() {
        if (sHttpWorker != null) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                httpLoop();
            }
        }, "mm-rx-http");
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

    private void httpLoop() {
        ServerSocket srv = null;
        int fails = 0;
        while (sRunning) {
            try {
                if (srv == null) {
                    srv = new ServerSocket();
                    srv.setReuseAddress(true);
                    srv.bind(new InetSocketAddress("127.0.0.1", HTTP_PORT));
                    sHttpServer = srv;
                    sHttpErr = "";
                    Log.i(TAG, "local http endpoint on 127.0.0.1:" + HTTP_PORT);
                }
                Socket sock;
                try {
                    sock = srv.accept();
                } catch (Throwable e) {
                    if (!sRunning) {
                        break;
                    }
                    closeQuietly(srv);
                    srv = null;
                    sHttpServer = null;
                    fails++;
                    sHttpBindFails = fails;
                    sHttpErr = "accept:" + e.getClass().getSimpleName();
                    if (fails >= HTTP_BIND_MAX) {
                        Log.w(TAG, "local http endpoint disabled after " + fails + " accept failures");
                        break;
                    }
                    sleep(HTTP_BIND_RETRY_MS);
                    continue;
                }
                serveHttp(sock);
            } catch (Throwable t) {
                closeQuietly(srv);
                srv = null;
                sHttpServer = null;
                fails++;
                sHttpBindFails = fails;
                sHttpErr = "bind:" + t.getClass().getSimpleName();
                Log.w(TAG, "http loop error: " + t);
                if (fails >= HTTP_BIND_MAX) {
                    break;
                }
                sleep(HTTP_BIND_RETRY_MS);
            }
        }
        closeQuietly(srv);
        sHttpServer = null;
    }

    private static void serveHttp(Socket sock) {
        InputStream in = null;
        java.io.OutputStream out = null;
        try {
            sock.setSoTimeout(3000);
            in = sock.getInputStream();
            out = sock.getOutputStream();
            String line = readLine(in);
            while (true) {
                String h = readLine(in);
                if (h == null || h.length() == 0) {
                    break;
                }
            }
            String path = "/";
            if (line != null) {
                String[] parts = line.split(" ");
                if (parts.length >= 2) {
                    path = parts[1];
                }
            }
            if (path.indexOf("/latest.jpg") < 0 && path.indexOf("/cur.jpg") < 0
                    && path.indexOf("/status") < 0) {
                writeText(out, "404 Not Found", "text/plain", "not found".getBytes("UTF-8"), null);
                return;
            }
            if (path.indexOf("/status") >= 0) {
                byte[] body = ("{" + statusFields() + "}").getBytes("UTF-8");
                writeText(out, "200 OK", "application/json", body, null);
                return;
            }
            serveLatest(out);
        } catch (Throwable t) {
            Log.w(TAG, "serve: " + t);
        } finally {
            closeQuietly(out);
            closeQuietly(in);
            closeQuietly(sock);
        }
    }

    private static void serveLatest(java.io.OutputStream out) throws Exception {
        Frame f = sLatestFrame;
        if (f == null || f.jpeg == null) {
            writeText(out, "404 Not Found", "text/plain", "no frame".getBytes("UTF-8"), null);
            return;
        }
        writeText(out, "200 OK", "image/jpeg", f.jpeg, f.md5);
    }

    private static void writeText(java.io.OutputStream out, String status, String type,
                                  byte[] body, String etag) throws Exception {
        StringBuilder sb = new StringBuilder(160);
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
          .append("Content-Type: ").append(type).append("\r\n")
          .append("Content-Length: ").append(body == null ? 0 : body.length).append("\r\n")
          .append("Cache-Control: no-store, must-revalidate\r\n")
          .append("Connection: close\r\n");
        if (etag != null && etag.length() > 0) {
            sb.append("ETag: \"").append(etag).append("\"\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        if (body != null && body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                bos.write(c);
            }
            if (bos.size() > 4096) {
                break;
            }
        }
        if (c < 0 && bos.size() == 0) {
            return null;
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private static void closeQuietly(ServerSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void closeQuietly(InputStream s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void closeQuietly(java.io.OutputStream s) {
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignore) {
            }
        }
    }
}
