package com.show.p7;

import android.util.Log;

import org.json.JSONObject;

/**
 * 智驾状态数据源（等价 SRViewer v1.10.115 的 com.xiaopeng.chejisr.LccSource）。
 *
 * 与车友实现逐项对齐（不改阈值、不加缓冲、不改命令）：
 *  1) 取值命令：dumpsys car_service 2>/dev/null | grep 'lastEvent' | grep -E 'SCU_(XPILOT_ST|ACC_ST)'
 *  2) 超时：6000 ms（等价车友 AdbShell.exec(ctx, cmd, 6000)）
 *  3) 解析：parseVal —— 定位 "int32Values: [" 之后、"]" 之前的片段，trim 后遇逗号只取第一段，Integer.parseInt
 *  4) 命中判定：行内含 SCU_XPILOT_ST 存 xp，含 SCU_ACC_ST 存 acc，两者都没取到则 err="dumpsys 未返回 XPILOT/ACC"
 *  5) 节奏：后台线程 "sr-lcc"，首轮 sleep 4 s，之后每轮 poll 后 sleep 2 s（6 s 一轮）
 *  6) 判据由前端按原样使用：xp>=5 → NGP，3<=xp<=4 → LCC，acc==3 且 xp<3 → ACC
 */
public final class LccSource {

    private static final String TAG = "P7Show-Lcc";

    /** 车友原文命令，勿改 */
    static final String CMD =
            "dumpsys car_service 2>/dev/null | grep 'lastEvent' | grep -E 'SCU_(XPILOT_ST|ACC_ST)'";

    /** 车友 AdbShell.exec 的超时 */
    private static final long EXEC_TIMEOUT_MS = 6000L;

    /** 首轮等待 / 轮询间隔，照抄 LccSource$1 */
    private static final long FIRST_DELAY_MS = 4000L;
    private static final long POLL_INTERVAL_MS = 2000L;

    private static final int INVALID = Integer.MIN_VALUE;

    private static final String PREFIX = "int32Values: [";

    /** adb 通道（等价车友 AdbShell，复用 MainActivity 已认证连接） */
    private static AdbClient adb;

    // 只由 sr-lcc 线程写，JS 线程只读
    private static int xp = INVALID;
    private static int acc = INVALID;
    private static String err = "未启动";
    private static volatile boolean running = false;
    private static long lastPollAt = 0L;

    private LccSource() {
    }

    public static int xp() {
        return xp;
    }

    public static int acc() {
        return acc;
    }

    public static String err() {
        return err;
    }

    public static long lastPollAt() {
        return lastPollAt;
    }

    /** 照抄车友 LccSource.parseVal */
    static int parseVal(String line) {
        if (line == null) {
            return INVALID;
        }
        int i = line.indexOf(PREFIX);
        if (i < 0) {
            return INVALID;
        }
        int s = i + PREFIX.length();
        int e = line.indexOf(']', s);
        if (e <= s) {
            return INVALID;
        }
        String seg = line.substring(s, e).trim();
        int c = seg.indexOf(',');
        if (c > 0) {
            seg = seg.substring(0, c).trim();
        }
        try {
            return Integer.parseInt(seg);
        } catch (Throwable th) {
            return INVALID;
        }
    }

    private static String exec(String cmd, long timeoutMs) {
        AdbClient c = adb;
        if (c == null) {
            return null;
        }
        String r;
        try {
            r = c.execShell(cmd, timeoutMs);
        } catch (Throwable th) {
            return null;
        }
        if (r == null) {
            return null;
        }
        try {
            JSONObject o = new JSONObject(r);
            if (!o.optBoolean("ok", false)) {
                return null;
            }
            return o.optString("output", "");
        } catch (Throwable th) {
            return null;
        }
    }

    /** 照抄车友 LccSource.poll */
    private static void poll() {
        String out = exec(CMD, EXEC_TIMEOUT_MS);
        if (out == null) {
            err = "adb 未授权";
            return;
        }
        int x = INVALID;
        int a = INVALID;
        String[] lines = out.split("\n");
        for (String line : lines) {
            int v = parseVal(line);
            if (v == INVALID) {
                continue;
            }
            if (line.contains("SCU_XPILOT_ST")) {
                x = v;
            } else if (line.contains("SCU_ACC_ST")) {
                a = v;
            }
        }
        if (x == INVALID && a == INVALID) {
            err = "dumpsys 未返回 XPILOT/ACC";
            return;
        }
        if (x != INVALID) {
            xp = x;
        }
        if (a != INVALID) {
            acc = a;
        }
        err = "";
        lastPollAt = System.currentTimeMillis();
    }

    /** 照抄车友 LccSource.start：单实例、后台线程、首轮 4 s、之后 2 s */
    public static void start(AdbClient client) {
        adb = client;
        if (running) {
            return;
        }
        running = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(FIRST_DELAY_MS);
                } catch (InterruptedException ignore) {
                    /* 忽略 */
                }
                while (running) {
                    try {
                        poll();
                    } catch (Throwable th) {
                        err = "poll 异常";
                        Log.w(TAG, "poll failed: " + th);
                    }
                    try {
                        Thread.sleep(POLL_INTERVAL_MS);
                    } catch (InterruptedException ignore) {
                        /* 忽略 */
                    }
                }
            }
        }, "sr-lcc");
        t.setDaemon(true);
        t.start();
    }

    /** JS 桥入口：只读缓存，等价车友 SrNative.getAdas() */
    public static String getAdas() {
        JSONObject o = new JSONObject();
        try {
            if (xp == INVALID) {
                o.put("xp", JSONObject.NULL);
            } else {
                o.put("xp", xp);
            }
            if (acc == INVALID) {
                o.put("acc", JSONObject.NULL);
            } else {
                o.put("acc", acc);
            }
            o.put("err", err == null ? "" : err);
            o.put("at", lastPollAt);
        } catch (Throwable th) {
            return "{\"xp\":null,\"acc\":null,\"err\":\"序列化失败\",\"at\":0}";
        }
        return o.toString();
    }
}
