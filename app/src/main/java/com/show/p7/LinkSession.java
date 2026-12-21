package com.show.p7;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * 仪表链路会话状态机（方案 v1.0 §7）。
 *
 * <p>核心变化：<b>取消 15 s 常态 30510 巡检</b>。一次会话（前台可见 → 退后台）只发
 * 两次 RPC：开（{@code p7setup.sh s}）与关（{@code p7setup.sh t}）。链路是否可用
 * 一律以<b>数据面收到帧</b>为准（7000 / 9999 收帧自证），不再轮询问仪表。
 *
 * <pre>
 * IDLE ──前台可见──▶ STARTING ──RPC 返回──▶ WAITING ──7000&amp;9999 首帧──▶ RUNNING
 *   ▲                    │                    │                            │
 *   │                    │回包空/超时          │8s 首帧超时                  │15s 无帧
 *   │                    ▼                    ▼                            ▼
 *   │               WAITING(兜底)          BACKOFF ──退避到点──▶ STARTING ─┘
 *   │                                        │
 *   └──────────── 退后台/熄火 → STOPPING ◀────┴── 连续 5 次 → DEGRADED
 * </pre>
 *
 * <p>约束：退避 5 → 10 → 20 → 40 → 60 s；连续失败 5 次熔断；失败不立即重试；
 * 本类只做本地计时（读内存计数），不产生任何额外 RPC。
 */
public final class LinkSession {

    private static final String TAG = "LinkSession";

    /** 会话状态。 */
    public enum State {
        IDLE, STARTING, WAITING, RUNNING, BACKOFF, STOPPING, DEGRADED
    }

    /** 退避序列（毫秒）：5 → 10 → 20 → 40 → 60，封顶 60。 */
    private static final long[] BACKOFF_MS = {5000L, 10000L, 20000L, 40000L, 60000L};
    /** 连续失败熔断阈值。 */
    private static final int FAIL_LIMIT = 5;
    /** 下发 s 之后等首帧的时长。 */
    private static final long WAIT_TIMEOUT_MS = 8000L;
    /** RUNNING 中数据面静默判定时长。 */
    private static final long SILENCE_MS = 15000L;
    /** 本地 tick（只读内存，不发 RPC）。 */
    private static final long TICK_MS = 1000L;

    private static final Object LOCK = new Object();

    private static State sState = State.IDLE;
    private static long sStateAt;
    private static int sFail;
    private static long sNextTryAt;
    private static boolean sForeground;
    private static boolean sSrSeen;
    private static boolean sMmSeen;
    private static String sNote = "init";
    private static LinkCmd.R sLastStart;
    private static LinkCmd.R sLastStop;
    private static int sStartSent;
    private static int sStopSent;
    private static Handler sTimer;
    private static boolean sTicking;
    /** application context，用于读取 assets 里的 p7setup.sh 并投送。 */
    private static Context sApp;
    /** 最近一次脚本投送结果（幂等流程，成功一次后不再重复搬运）。 */
    private static volatile LinkScript.Result sScript;

    private LinkSession() {
    }

    /** 进程启动时注入 application context（P7App#onCreate 调用）。 */
    public static void init(Context ctx) {
        if (ctx == null) {
            return;
        }
        sApp = ctx.getApplicationContext() == null ? ctx : ctx.getApplicationContext();
    }

    /** 手动确保脚本在位（UI/排障入口）：FTP 优先，不支持写则回退分片。 */
    public static LinkScript.Result deployScript() {
        ensureScript();
        return sScript;
    }

    /**
     * 确保仪表侧 {@code /data/p7assist/p7setup.sh} 在位且一致。
     *
     * <p>幂等：远端 md5 与本地一致直接返回，只在缺失/不一致时才搬运。
     * 投送失败只记录，不抛异常、不重试——后续 {@code s} 会拿到
     * {@code ok=0 err=SCRIPT_MISSING}，由状态机退避驱动下一轮再试。
     */
    private static void ensureScript() {
        Context ctx = sApp;
        if (ctx == null) {
            Log.w(TAG, "script| 无 context，跳过投送（仅发 s）");
            return;
        }
        try {
            LinkScript.Result r = LinkScript.deploy(ctx);
            sScript = r;
            Log.i(TAG, "script| " + (r == null ? "null" : r.summary()));
            if (r != null && r.fallback) {
                Log.w(TAG, "script| " + LinkScript.FALLBACK_TAG);
            }
        } catch (Throwable t) {
            Log.w(TAG, "script| 投送异常：" + t);
        }
    }

    /* ------------------------------ 对外入口 ------------------------------ */

    /** 前台可见：IDLE / DEGRADED 时发起一次拉起。 */
    public static void onForeground() {
        boolean go;
        synchronized (LOCK) {
            sForeground = true;
            go = (sState == State.IDLE || sState == State.DEGRADED);
            if (sState == State.DEGRADED) {
                sFail = 0;
                sNote = "前台可见，熔断复位";
            }
        }
        if (go) {
            beginStart("foreground");
        } else {
            ensureTimer();
        }
    }

    /** 退后台 / 熄火：本次会话收尾，发一次 t。 */
    public static void onBackground() {
        synchronized (LOCK) {
            sForeground = false;
            if (sState == State.IDLE || sState == State.STOPPING) {
                return;
            }
        }
        beginStop("background");
    }

    /** 主动拉起（供桥接层/UI 调用）。 */
    public static void start() {
        beginStart("manual");
    }

    /** 主动停止。 */
    public static void stop() {
        beginStop("manual");
    }

    /** Activity 销毁时释放定时器（不发 RPC）。 */
    public static void shutdown() {
        synchronized (LOCK) {
            sTicking = false;
            if (sTimer != null) {
                sTimer.removeCallbacksAndMessages(null);
                sTimer = null;
            }
            sState = State.IDLE;
            sNote = "shutdown";
            sFail = 0;
        }
    }

    public static State state() {
        synchronized (LOCK) {
            return sState;
        }
    }

    /* ------------------------------ 拉起 / 停止 ------------------------------ */

    private static void beginStart(String why) {
        synchronized (LOCK) {
            if (sState == State.STARTING || sState == State.STOPPING) {
                sNote = "inFlight，复用上一次结果";
                return;
            }
            sState = State.STARTING;
            sStateAt = now();
            sStartSent++;
            sSrSeen = false;
            sMmSeen = false;
            sNote = "下发 s（" + why + "）";
        }
        ensureTimer();

        new Thread(new Runnable() {
            @Override
            public void run() {
                /* 先确保仪表侧脚本在位（幂等：远端 md5 一致即跳过），再发一条短命令；
                 * 投送失败不改写命令、不重试，让 s 自然返回 ok=0 err=SCRIPT_MISSING，
                 * 由 BACKOFF 退避驱动而不是在这里自旋。 */
                ensureScript();
                /* 一条短命令一次 RPC，失败不重试 */
                /* 这里刻意用整链路 s/t（不是 s1/s2/t1/t2）：LinkSession 是「整链路会话」，
                 * 同时跟踪 sr/mm 两条链路（sSrSeen / sMmSeen），单链路启停由入口侧
                 * LinkToggleBridge 用 s1/t1/s2/t2 单独下发。两套口径不要互换。 */
                LinkCmd.R r;
                try {
                    r = LinkCmd.execShort(LinkCmd.CMD_START);
                } catch (Throwable t) {
                    r = new LinkCmd.R();
                    r.cmd = LinkCmd.CMD_START;
                    r.err = String.valueOf(t);
                    r.out = "";
                }
                String ok = LinkCmd.kv(r.out, "ok");
                synchronized (LOCK) {
                    sLastStart = r;
                    /* 回包不是成功判据：无论 ok/空/超时，都进 WAITING 等数据面 */
                    if (!r.empty && LinkCmd.truthy(ok)) {
                        sNote = "s 已执行，等数据面首帧";
                    } else if (r.empty) {
                        sNote = "s 回包为空（控制面堵塞），靠数据面兜底，不重试";
                    } else {
                        sNote = "s 返回 ok=" + ok + "，等数据面首帧";
                    }
                    if (sState == State.STARTING) {
                        sState = State.WAITING;
                        sStateAt = now();
                    }
                }
                Log.i(TAG, "start| " + r.brief() + " note=" + sNote);
            }
        }, "link-start").start();
    }

    private static void beginStop(String why) {
        synchronized (LOCK) {
            sState = State.STOPPING;
            sStateAt = now();
            sStopSent++;
            sNote = "下发 t（" + why + "）";
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                LinkCmd.R r;
                try {
                    r = LinkCmd.execShort(LinkCmd.CMD_STOP);
                } catch (Throwable t) {
                    r = new LinkCmd.R();
                    r.cmd = LinkCmd.CMD_STOP;
                    r.err = String.valueOf(t);
                    r.out = "";
                }
                synchronized (LOCK) {
                    sLastStop = r;
                    sState = State.IDLE;
                    sStateAt = now();
                    sFail = 0;
                    sSrSeen = false;
                    sMmSeen = false;
                    sNote = r.empty ? "t 回包为空（不重试）" : "已停止";
                }
                Log.i(TAG, "stop| " + r.brief());
            }
        }, "link-stop").start();
    }

    /* ------------------------------ 定时器 ------------------------------ */

    private static void ensureTimer() {
        synchronized (LOCK) {
            if (sTicking) {
                return;
            }
            sTicking = true;
            if (sTimer == null) {
                sTimer = new Handler(Looper.getMainLooper());
            }
        }
        sTimer.postDelayed(TICK, TICK_MS);
    }

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            boolean go = false;
            synchronized (LOCK) {
                if (!sTicking) {
                    return;
                }
            }
            try {
                go = tick();
            } catch (Throwable t) {
                Log.w(TAG, "tick failed: " + t);
            }
            if (go) {
                beginStart("backoff");
            }
            synchronized (LOCK) {
                if (sTicking && sTimer != null) {
                    sTimer.postDelayed(this, TICK_MS);
                }
            }
        }
    };

    /** 单次状态推进；返回 true 表示退避到点需要重发 s。 */
    private static boolean tick() {
        long now = now();
        long srAt = srFrameAt();
        long mmAt = mmFrameAt();
        boolean needStart = false;

        synchronized (LOCK) {
            if (fresh(srAt, now)) {
                sSrSeen = true;
            }
            if (fresh(mmAt, now)) {
                sMmSeen = true;
            }
            switch (sState) {
                case WAITING:
                    if (sSrSeen && sMmSeen) {
                        sState = State.RUNNING;
                        sStateAt = now;
                        sFail = 0;
                        sNote = "双链路首帧齐，会话就绪";
                    } else if (now - sStateAt > WAIT_TIMEOUT_MS) {
                        enterBackoff(now, "首帧超时（sr=" + (sSrSeen ? 1 : 0)
                                + " mm=" + (sMmSeen ? 1 : 0) + "）");
                    }
                    break;
                case RUNNING:
                    if (now - Math.max(srAt, mmAt) > SILENCE_MS) {
                        enterBackoff(now, "数据面静默 >15s");
                    }
                    break;
                case BACKOFF:
                    if (now >= sNextTryAt) {
                        sNote = "退避到点，重发 s";
                        sState = State.STARTING;
                        sStateAt = now;
                        sStartSent++;
                        sSrSeen = false;
                        sMmSeen = false;
                        needStart = true;
                    }
                    break;
                case DEGRADED:
                case IDLE:
                case STARTING:
                case STOPPING:
                default:
                    break;
            }
        }
        return needStart;
    }

    /** 记一次失败并按 5/10/20/40/60 退避；连续 5 次熔断进 DEGRADED。 */
    private static void enterBackoff(long now, String why) {
        sFail++;
        if (sFail >= FAIL_LIMIT) {
            sState = State.DEGRADED;
            sStateAt = now;
            sNote = why + "；连续失败 " + sFail + " 次熔断，等下一次前台可见";
            Log.w(TAG, "degraded| " + sNote);
            return;
        }
        long d = BACKOFF_MS[Math.min(sFail - 1, BACKOFF_MS.length - 1)];
        sNextTryAt = now + d;
        sState = State.BACKOFF;
        sStateAt = now;
        sNote = why + "；第 " + sFail + " 次失败，退避 " + (d / 1000) + "s";
        Log.w(TAG, "backoff| " + sNote);
    }

    /* ------------------------------ 数据面自证 ------------------------------ */

    private static long srFrameAt() {
        try {
            return SrReceiverService.lastAnyFrameMs();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static long mmFrameAt() {
        try {
            return MiniMapRxService.lastFrameMs();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static boolean fresh(long at, long now) {
        if (at <= 0) {
            return false;
        }
        long age = now - at;
        if (age < 0) {
            age = -age;
        }
        return age < SILENCE_MS;
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    /* ------------------------------ 状态输出 ------------------------------ */

    /** 供桥接层/浮窗展示的 JSON。 */
    public static String statusJson() {
        State st;
        int fail;
        boolean sr;
        boolean mm;
        String note;
        int st1;
        int st2;
        LinkCmd.R ls;
        LinkCmd.R lp;
        synchronized (LOCK) {
            st = sState;
            fail = sFail;
            sr = sSrSeen;
            mm = sMmSeen;
            note = sNote;
            st1 = sStartSent;
            st2 = sStopSent;
            ls = sLastStart;
            lp = sLastStop;
        }
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"state\":\"").append(st.name()).append('"');
        sb.append(",\"fail\":").append(fail);
        sb.append(",\"sr_seen\":").append(sr);
        sb.append(",\"mm_seen\":").append(mm);
        sb.append(",\"rpc_start\":").append(st1);
        sb.append(",\"rpc_stop\":").append(st2);
        sb.append(",\"note\":\"").append(esc(note)).append('"');
        sb.append(",\"last_start\":\"").append(ls == null ? "" : esc(ls.brief())).append('"');
        sb.append(",\"last_stop\":\"").append(lp == null ? "" : esc(lp.brief())).append('"');
        LinkScript.Result sc = sScript;
        sb.append(",\"script_ok\":").append(sc != null && sc.ok);
        sb.append(",\"script_mode\":\"").append(sc == null ? "" : esc(sc.mode)).append('"');
        sb.append(",\"script_fallback\":").append(sc != null && sc.fallback);
        sb.append(",\"script_note\":\"").append(sc == null ? "" : esc(sc.note)).append('"');
        sb.append('}');
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace('\n', ' ').replace('\r', ' ');
    }

    /* ------------------------------ 运维动作 ------------------------------ */

    /** 一键还原 SR：停进程 + 删投送文件 + 撤自启（后台执行，单条短命令）。 */
    public static void restoreSr() {
        sendOnce("restore-sr", LinkCmd.CMD_RESTORE_SR);
    }

    /** 一键还原小地图。 */
    public static void restoreMm() {
        sendOnce("restore-mm", LinkCmd.CMD_RESTORE_MM);
    }

    /** 只撤开机自启（不动运行进程）。 */
    public static void cutAutoboot() {
        sendOnce("cut-autoboot", LinkCmd.CMD_CUT_AUTOBOOT);
    }

    /** 单条短命令一次性下发（运维动作用，不进入会话流程）。 */
    public static void sendOnce(final String tag, final String cmd) {
        if (cmd == null || cmd.length() == 0) {
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                LinkCmd.R r;
                try {
                    r = LinkCmd.execShort(cmd);
                } catch (Throwable t) {
                    r = new LinkCmd.R();
                    r.cmd = cmd;
                    r.err = String.valueOf(t);
                }
                Log.i(TAG, tag + "| " + r.brief());
            }
        }, "link-" + tag).start();
    }
}
