package com.show.p7;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Locale;

/**
 * 小地图【常驻推流】接收服务（车机侧，端口 7003）。
 *
 * 与旧方案的区别：旧方案由本 App 主动走 30510 RPC 去仪表抓单帧（单连接串行、回包恒空、
 * 提不了帧率）；本服务反过来——仪表侧常驻进程（/data/mm/mmstream.sh + mmgrab.sh）
 * 主动把帧推到车机，本服务只做长连接接收与帧分发，全程不经过 30510。
 *
 * 线协议（由 mmgrab.sh 生成）：
 *   ASCII 行  "MMF <len>\n"  后紧跟 <len> 字节 JPEG 本体
 *   以 '#' 开头的行是仪表侧日志，忽略
 *
 * 所以这里不能用 BufferedReader 读（会把二进制当文本吃掉），必须自己按字节读行 + readFully。
 */
public final class MinimapStreamService extends Service {

    private static final String TAG = "P7MM";

    public static final int PORT = 7003;
    public static final String ACTION_START = "com.show.p7.mm.START";
    public static final String ACTION_STOP = "com.show.p7.mm.STOP";

    private static final String CHANNEL_ID = "mm_stream";
    private static final int NOTIFY_ID = 7103;

    private static final int MAX_LINE = 256;
    private static final int MIN_FRAME = 1024;
    private static final int MAX_FRAME = 512 * 1024;

    /** 一帧到达时的回调（在主循环线程上调用，禁止做 UI 操作） */
    public interface FrameSink {
        void onFrame(byte[] jpeg, long atMs, long seq);
    }

    private static volatile FrameSink sSink;
    private static volatile byte[] sLatest;
    private static volatile long sLastFrameMs;
    private static volatile long sLastSize;
    private static volatile long sFrames;
    private static volatile long sConns;
    private static volatile long sBadFrames;
    private static volatile String sPeer = "";
    private static volatile String sError = "";
    private static volatile boolean sRunning;
    private static volatile int sListenPort = PORT;

    private volatile boolean stopFlag;
    private Thread worker;
    private ServerSocket server;
    private NotificationManager nm;
    private final Object lock = new Object();

    public static void setSink(FrameSink sink) {
        sSink = sink;
    }

    public static boolean isRunning() {
        return sRunning;
    }

    public static byte[] latest() {
        return sLatest;
    }

    public static long lastFrameMs() {
        return sLastFrameMs;
    }

    /** 供桥层 / 前端查询的状态对象 */
    public static String statusJson() {
        long now = SystemClock.elapsedRealtime();
        long age = sLastFrameMs > 0 ? (now - sLastFrameMs) : -1;
        StringBuilder sb = new StringBuilder(320);
        sb.append('{');
        sb.append("\"running\":").append(sRunning);
        sb.append(",\"port\":").append(sListenPort);
        sb.append(",\"channel\":\"mmstream-7003\"");
        sb.append(",\"legacy_30510\":false");
        sb.append(",\"frames\":").append(sFrames);
        sb.append(",\"conns\":").append(sConns);
        sb.append(",\"bad_frames\":").append(sBadFrames);
        sb.append(",\"last_frame_ms\":").append(sLastFrameMs);
        sb.append(",\"frame_age_ms\":").append(age);
        sb.append(",\"size\":").append(sLastSize);
        sb.append(",\"peer\":").append(jsonStr(sPeer));
        sb.append(",\"error\":").append(jsonStr(sError));
        sb.append('}');
        return sb.toString();
    }

    static String jsonStr(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder(s.length() + 16);
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        b.append('"');
        return b.toString();
    }

    public static void startService(Context ctx) {
        Intent i = new Intent(ctx, MinimapStreamService.class);
        i.setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Throwable t) {
            Log.w(TAG, "startService failed: " + t);
        }
    }

    public static void stopService(Context ctx) {
        Intent i = new Intent(ctx, MinimapStreamService.class);
        i.setAction(ACTION_STOP);
        try {
            ctx.startService(i);
        } catch (Throwable t) {
            Log.w(TAG, "stopService failed: " + t);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "小地图推流", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                if (nm != null) nm.createNotificationChannel(ch);
            }
        } catch (Throwable t) {
            Log.w(TAG, "channel: " + t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            shutdown();
            stopForegroundCompat();
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundCompat();
        startLoop();
        return START_STICKY;
    }

    private void startForegroundCompat() {
        try {
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                b = new Notification.Builder(this, CHANNEL_ID);
            } else {
                b = new Notification.Builder(this);
            }
            b.setContentTitle("小地图推流")
                    .setContentText("常驻接收仪表 7003 帧流")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setOngoing(true);
            startForeground(NOTIFY_ID, b.build());
        } catch (Throwable t) {
            Log.w(TAG, "startForeground: " + t);
        }
    }

    private void stopForegroundCompat() {
        try {
            stopForeground(true);
        } catch (Throwable ignore) {
        }
    }

    private void startLoop() {
        synchronized (lock) {
            if (worker != null && worker.isAlive()) return;
            stopFlag = false;
            worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop();
                }
            }, "p7-mm-accept");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void shutdown() {
        synchronized (lock) {
            stopFlag = true;
            try {
                if (server != null) server.close();
            } catch (Throwable ignore) {
            }
            server = null;
        }
        sRunning = false;
    }

    @Override
    public void onDestroy() {
        shutdown();
        sSink = null;
        super.onDestroy();
    }

    // ---------------- 接收主循环 ----------------

    private void acceptLoop() {
        int backoff = 2000;
        while (!stopFlag) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(PORT));
                synchronized (lock) {
                    server = ss;
                }
                sRunning = true;
                sError = "";
                sListenPort = PORT;
                backoff = 2000;
                Log.i(TAG, "listen on " + PORT);
            } catch (Throwable t) {
                sRunning = false;
                sError = "bind:" + t;
                Log.w(TAG, "bind failed: " + t);
                sleep(backoff);
                backoff = Math.min(backoff * 2, 30000);
                continue;
            }

            while (!stopFlag) {
                Socket c = null;
                try {
                    c = ss.accept();
                    sConns++;
                    sPeer = c.getInetAddress() == null ? "" : c.getInetAddress().getHostAddress();
                    Log.i(TAG, "peer connected: " + sPeer);
                    readStream(c);
                } catch (Throwable t) {
                    if (!stopFlag) {
                        sError = "accept/read:" + t;
                        Log.w(TAG, "conn end: " + t);
                    }
                } finally {
                    if (c != null) {
                        try {
                            c.close();
                        } catch (Throwable ignore) {
                        }
                    }
                }
                if (!stopFlag) sPeer = "";
            }

            try {
                ss.close();
            } catch (Throwable ignore) {
            }
            synchronized (lock) {
                server = null;
            }
        }
        sRunning = false;
    }

    /** 单条长连接内持续读帧；仪表断开即返回，外层重新 accept */
    private void readStream(Socket c) throws IOException {
        c.setSoTimeout(45000);           // 45 s 无字节视为断流
        c.setTcpNoDelay(true);
        InputStream in = new BufferedInputStream(c.getInputStream(), 64 * 1024);
        OutputStream out = null;
        try {
            out = c.getOutputStream();
            // 握手提示：让仪表侧 nc 立即可写，不依赖半关闭
            out.write("MMOK\n".getBytes("US-ASCII"));
            out.flush();
        } catch (Throwable ignore) {
            out = null;
        }

        byte[] lineBuf = new byte[MAX_LINE];
        while (!stopFlag) {
            String line;
            try {
                line = readLine(in, lineBuf);
            } catch (SocketTimeoutException te) {
                // 断流：仪表侧可能在重启，抛出去让外层重连
                throw new IOException("read timeout");
            }
            if (line == null) return;            // EOF，正常断开
            if (line.length() == 0) continue;
            if (line.charAt(0) == '#') continue; // 仪表侧日志

            if (!line.startsWith("MMF ")) {
                sBadFrames++;
                continue;
            }
            int len;
            try {
                len = Integer.parseInt(line.substring(4).trim());
            } catch (Throwable t) {
                sBadFrames++;
                continue;
            }
            if (len < MIN_FRAME || len > MAX_FRAME) {
                sBadFrames++;
                Log.w(TAG, "bad len " + len);
                // 长度非法时无法安全跳过，直接断连重来
                return;
            }
            byte[] frame = new byte[len];
            if (!readFully(in, frame)) {
                sBadFrames++;
                return;
            }
            // JPEG 校验：SOI + EOI
            if ((frame[0] & 0xFF) != 0xFF || (frame[1] & 0xFF) != 0xD8
                    || (frame[len - 2] & 0xFF) != 0xFF || (frame[len - 1] & 0xFF) != 0xD9) {
                sBadFrames++;
                Log.w(TAG, "bad jpeg head/tail");
                continue;
            }
            sLatest = frame;
            sLastSize = len;
            sLastFrameMs = SystemClock.elapsedRealtime();
            sFrames++;
            FrameSink sink = sSink;
            if (sink != null) {
                try {
                    sink.onFrame(frame, sLastFrameMs, sFrames);
                } catch (Throwable t) {
                    Log.w(TAG, "sink: " + t);
                }
            }
        }
    }

    private static String readLine(InputStream in, byte[] buf) throws IOException {
        int n = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return n == 0 ? null : new String(buf, 0, n, "US-ASCII");
            if (b == '\n') return new String(buf, 0, n, "US-ASCII");
            if (b == '\r') continue;
            if (n >= buf.length - 1) {
                // 超长行：丢弃并视为脏数据
                while (true) {
                    int x = in.read();
                    if (x < 0 || x == '\n') break;
                }
                return "";
            }
            buf[n++] = (byte) b;
        }
    }

    private static boolean readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int r = in.read(dst, off, dst.length - off);
            if (r < 0) return false;
            off += r;
        }
        return true;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }
}
