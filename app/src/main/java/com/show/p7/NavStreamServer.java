package com.show.p7;

import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 常驻取数服务端（v2.2.8-beta56）
 *
 * 背景：改造前车辆数据与导航数据都靠 AdbClient 每轮「拼命令 → OPEN shell → 读回 → CLSE」
 * 的 adb 轮询拿，连接一抖就整轮丢数据，且常驻代理（carprobe / 17466 之外的辅助）一旦
 * 断流就自动退回轮询，表现为「老退回 adb 轮询」。
 *
 * 现在改成：车机侧用 shell 身份常驻两条推流（assets/nav/p7nav.sh、p7car.sh），
 * 各开一条到 127.0.0.1 的长连接，本类在本机回环上监听并逐行接收：
 *  - 17667：导航 logcat 行 → NavSource.feedLine()
 *  - 17668：dumpsys car_service 片段，@@P7FRAME@@ 分帧 → AdbClient.feedCarDump()
 *
 * 约束：
 *  1) ServerSocket 只创建一次，accept 循环内断线只重连不重建端口；
 *  2) 读线程只做切分与投递，解析仍由 NavSource / AdbClient 原有逻辑完成，禁止在此做 IO 等待；
 *  3) 端口只绑 127.0.0.1，不暴露到外部网络。
 */
public final class NavStreamServer {

    public static final int NAV_PORT = 17667;
    public static final int CAR_PORT = 17668;

    private static final String TAG = "P7ShowStream";
    private static final String SEP = "@@P7FRAME@@";
    private static final int ACCEPT_TIMEOUT_MS = 2000;
    private static final int READ_TIMEOUT_MS = 30000;

    private final AdbClient adb;

    private volatile boolean stopped;
    private volatile ServerSocket navServer;
    private volatile ServerSocket carServer;
    private volatile long navAt;
    private volatile long carAt;
    private volatile int navReconn;
    private volatile int carReconn;
    private volatile int navLines;
    private volatile int carFrames;
    private final java.util.concurrent.BlockingQueue<String> navQueue =
            new java.util.concurrent.LinkedBlockingQueue<String>(4000);
    // 车况帧只要最新：单帧 30-74 KB，留 16 个位足够，绝不堆内存
    private final java.util.concurrent.BlockingQueue<String> carQueue =
            new java.util.concurrent.LinkedBlockingQueue<String>(16);
    private volatile int streamDropped;


    public NavStreamServer(AdbClient adb) {
        this.adb = adb;
    }

    public void start() {
        startParsers();
        spawn("p7-nav-stream", NAV_PORT, true);
        spawn("p7-car-stream", CAR_PORT, false);
        Log.i(TAG, "server started nav=" + NAV_PORT + " car=" + CAR_PORT);
    }

    public void stop() {
        stopped = true;
        closeQuietly(navServer);
        closeQuietly(carServer);
        navServer = null;
        carServer = null;
    }

    /** 诊断串：给参数页看两条流的新鲜度与重连次数。 */
    public String status() {
        long now = System.currentTimeMillis();
        return "navAt=" + (navAt > 0 ? (now - navAt) : -1)
                + " carAt=" + (carAt > 0 ? (now - carAt) : -1)
                + " navLines=" + navLines + " navReconn=" + navReconn
                + " carFrames=" + carFrames + " carReconn=" + carReconn;
    }

    public long lastNavAt() {
        return navAt;
    }

    public long lastCarAt() {
        return carAt;
    }

    private void spawn(final String name, final int port, final boolean nav) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop(name, port, nav);
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    private void acceptLoop(String name, int port, boolean nav) {
        while (!stopped) {
            ServerSocket srv = ensureServer(port, nav);
            if (srv == null) {
                sleepQuietly(1000L);
                continue;
            }
            Socket sock = null;
            try {
                srv.setSoTimeout(ACCEPT_TIMEOUT_MS);
                sock = srv.accept();
                sock.setSoTimeout(READ_TIMEOUT_MS);
                sock.setTcpNoDelay(true);
                // beta36：p7nav.sh 改 4s 短轮次（每轮新建连接），只在首次/每 200 次记录一次，避免刷日志
                if (!nav || navReconn == 0 || (navReconn % 200) == 0) {
                    Log.i(TAG, name + " connected from " + sock.getRemoteSocketAddress());
                }
                spawnReader(sock, nav);
                // beta70 修复：连接已移交读线程，accept 线程必须放弃所有权。
                // 此前 finally 里无条件 closeQuietly(sock)，读线程刚拿到 InputStream
                // 就被对端关连接 —— 表现为「连上即断、navLines/carFrames 恒为 0」。
                sock = null;
            } catch (Throwable th) {
                // accept 超时是正常空转，不打日志，避免 2s 一条刷满 logcat
                if (!stopped && !(th instanceof java.net.SocketTimeoutException)) {
                    Log.w(TAG, name + " accept/read: " + th.getClass().getSimpleName() + ":" + th.getMessage());
                }
            } finally {
                closeQuietly(sock);
                if (nav) {
                    navReconn++;
                } else {
                    carReconn++;
                }
            }
            if (!stopped) {
                sleepQuietly(500L);
            }
        }
    }

    private ServerSocket ensureServer(int port, boolean nav) {
        ServerSocket cur = nav ? navServer : carServer;
        if (cur != null && !cur.isClosed()) {
            return cur;
        }
        ServerSocket s = null;
        try {
            s = new ServerSocket();
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 4);
            Log.i(TAG, "listening 127.0.0.1:" + port);
        } catch (Throwable th) {
            Log.w(TAG, "bind " + port + " failed: " + th.getMessage());
            closeQuietly(s);
            return null;
        }
        if (nav) {
            navServer = s;
        } else {
            carServer = s;
        }
        return s;
    }

    /**
     * 读线程：只做「读字节 → 切分 → 投递」，绝不在本线程里做解析。
     *
     * beta69 治本点：beta65 时 readLoop 直接在 accept 线程里同步跑，且解析
     * （NavSource.feedLine / AdbClient.feedCarDump）也压在这个线程上，结果是
     *   1) accept 线程被一条连接长期占用，新连接排不进 backlog（现场那条
     *      SYN_SENT 就是它），断线后靠 500ms 重连也补不回来；
     *   2) 解析慢 → 不再 read → recv-q 涨到 1 MB（现场实测），对端 nc 被顶死，
     *      整条推流停止。
     * 现在 accept 后立刻交给独立读线程，读线程只投递，解析交给 parseLoop。
     */
    private void readLoop(Socket sock, boolean nav) {
        BufferedReader r = null;
        try {
            // 回环缓冲：导航是低频小行 64 KB 够用；车况单帧 30-74 KB 给到 256 KB，
            // 免得一帧被内核切成两段读。读不动时反压落在脚本侧 logcat/dumpsys，
            // 丢的是历史堆压，最新帧一定进得来。
            sock.setReceiveBufferSize(nav ? 64 * 1024 : 256 * 1024);
        } catch (Throwable th) {
            // 尽力而为，失败不影响读取
        }
        try {
            r = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8), 8192);
            StringBuilder buf = new StringBuilder(16384);
            String line;
            while (!stopped && (line = nextLine(r)) != null) {
                if (nav) {
                    if (line.length() == 0) {
                        continue;
                    }
                    navAt = System.currentTimeMillis();
                    navLines++;
                    if ((navLines % 500) == 1) {
                        Log.i(TAG, "nav lines=" + navLines + " drop=" + streamDropped);
                    }
                    post(navQueue, line);
                } else {
                    if (line.trim().length() == 0) {
                        continue;
                    }
                    if (line.contains(SEP)) {
                        String frame = buf.toString();
                        buf.setLength(0);
                        if (frame.length() > 0) {
                            carAt = System.currentTimeMillis();
                            carFrames++;
                            if ((carFrames % 30) == 1) {
                                Log.i(TAG, "car frames=" + carFrames + " drop=" + streamDropped);
                            }
                            post(carQueue, frame);
                        }
                        continue;
                    }
                    buf.append(line).append('\n');
                    // 1 MB 仍无分隔符才认定帧边界丢失；正常单帧 30-74 KB 绝不触发
                    if (buf.length() > 1024 * 1024) {
                        buf.setLength(0);
                    }
                }
            }
        } catch (Throwable th) {
            if (!stopped && !(th instanceof java.net.SocketTimeoutException)) {
                Log.w(TAG, "readLoop end: " + th.getClass().getSimpleName());
            }
        } finally {
            closeQuietly(r);
        }
    }

    /**
     * 读一行；READ_TIMEOUT_MS 内没有数据只当作「空闲」，不当作断线。
     *
     * beta70 第二处修复：导航推流是事件驱动的（logcat 里出现 updateNaviInfo
     * 之类的行才推一条），空闲几分钟完全正常；此前 readLine 抛
     * SocketTimeoutException 直接被外层 catch 吞掉并结束读线程，等于每 30 秒
     * 掐断一次连接 —— 连接刚建立就被关，navLines 恒为 0。车况流 1 秒一帧不会
     * 触发，所以只有导航侧烂掉。
     */
    private String nextLine(BufferedReader r) throws java.io.IOException {
        while (!stopped) {
            try {
                return r.readLine();
            } catch (java.net.SocketTimeoutException ste) {
                // 空闲保活，继续等下一行
            }
        }
        return null;
    }

    /** 投递到有界队列：满了丢最旧，保证消费端拿到的永远是最新帧。 */
    private void post(java.util.concurrent.BlockingQueue<String> q, String s) {
        if (q == null) {
            return;
        }
        if (q.offer(s)) {
            return;
        }
        q.poll();
        streamDropped++;
        q.offer(s);
    }

    private void startParsers() {
        spawnParser("p7-nav-parse", navQueue, true);
        spawnParser("p7-car-parse", carQueue, false);
    }

    private void spawnParser(final String name, final java.util.concurrent.BlockingQueue<String> q,
                             final boolean nav) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!stopped) {
                    String item;
                    try {
                        item = q.poll(500L, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    if (item == null) {
                        continue;
                    }
                    try {
                        if (nav) {
                            NavSource.feedLine(item);
                        } else {
                            adb.feedCarDump(item);
                        }
                    } catch (Throwable th) {
                        // 单行/单帧解析异常不能断流
                    }
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
    }

    /** accept 后立刻起独立读线程，accept 线程马上回去等下一个连接。 */
    private void spawnReader(final Socket sock, final boolean nav) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop(sock, nav);
            }
        }, nav ? "p7-nav-read" : "p7-car-read");
        t.setDaemon(true);
        t.start();
    }

    private static void closeQuietly(Object o) {
        try {
            if (o instanceof ServerSocket) {
                ((ServerSocket) o).close();
            } else if (o instanceof Socket) {
                ((Socket) o).close();
            } else if (o instanceof BufferedReader) {
                ((BufferedReader) o).close();
            }
        } catch (Throwable ignored) {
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
